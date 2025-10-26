package com.czunigag.mediaserver.adapters.subs;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.czunigag.mediaserver.core.subtitles.SubtitleHit;
import com.czunigag.mediaserver.core.subtitles.SubtitleProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class OpenSubtitlesClient implements SubtitleProvider {

    private static final Logger log = LoggerFactory.getLogger(OpenSubtitlesClient.class);

    private final HttpClient http;

    private final ObjectMapper om = new ObjectMapper();

    @Value("${subs.opensubs.apiUrl:https://api.opensubtitles.com/api/v1}")
    String apiUrl;

    @Value("${subs.opensubs.apiKey:}")
    String apiKey;

    @Value("${subs.opensubs.userAgent:media-server/1.0}")
    String userAgent;

    // 3→2 normalization (unchanged) ...
    private static final Map<String, String> L3_TO_L2 = Map.ofEntries(
            Map.entry("eng", "en"), Map.entry("spa", "es"), Map.entry("por", "pt"),
            Map.entry("fra", "fr"), Map.entry("ita", "it"),
            Map.entry("deu", "de"), Map.entry("ger", "de"),
            Map.entry("jpn", "ja"), Map.entry("kor", "ko"),
            Map.entry("zho", "zh"), Map.entry("chi", "zh"));

    @Override
    public List<SubtitleHit> search(
            String filename, String title, Integer year,
            String imdbId, String tmdbId,
            String moviehash, Long moviebytesize,
            List<String> langs) {
        try {
            if (apiKey == null || apiKey.isBlank()) {
                log.warn("[opensubs] Api-Key no configurada; configure subs.opensubs.apiKey u OPENSUBS_API_KEY");
            }

            // ---------- Pass A: best signal (IDs > hash > filename) ----------
            var primaryParams = buildParams(filename, title, year, imdbId, tmdbId, moviehash, moviebytesize, langs);
            primaryParams.putIfAbsent("type", "movie"); // helps accuracy for films

            var primary = doSearch(primaryParams, "A");
            if (!primary.isEmpty()) {
                return primary;
            }

            // ---------- Pass B: clean text query (fallback) ----------
            // Only do this if we didn't have IMDb/TMDB id; if we did and got 0, it’s likely
            // not found.
            if (!notBlank(imdbId) && !notBlank(tmdbId)) {
                String cleaned = cleanTitle(title != null ? title : fromFileName(filename));
                if (!cleaned.isBlank()) {
                    var fallbackParams = new TreeMap<String, String>();
                    copyLangs(langs, fallbackParams);
                    fallbackParams.put("query", cleaned.toLowerCase(Locale.ROOT) + (year != null ? " " + year : ""));
                    if (year != null) {
                        fallbackParams.put("year", String.valueOf(year));
                    }
                    fallbackParams.put("type", "movie");
                    fallbackParams.put("machine_translated", "exclude");

                    var fallback = doSearch(fallbackParams, "B");
                    if (!fallback.isEmpty()) {
                        return fallback;
                    }
                }
            }

            return List.of();
        } catch (Exception e) {
            log.error("[opensubs] search error: {}", e.toString(), e);
            return List.of();
        }
    }

    @Override
    public Optional<Path> downloadTo(Path outDir, SubtitleHit hit) {
        try {
            Files.createDirectories(outDir);
            Path tmp = outDir.resolve("tmp_" + hit.lang() + "." + hit.ext());

            String url = hit.downloadUrl();
            log.debug("url={}",hit.downloadUrl());
            log.debug("fileId={}",hit.fileId());
            if (url == null || url.isBlank()) {
                if (hit.fileId() <= 0) {
                    log.warn("[opensubs] cannot download: no download_url and no file_id");
                    return Optional.empty();
                }
                // POST /download {"file_id": <id>}
                var body = "{\"file_id\":" + hit.fileId() + "}";
                log.debug("body={}",body);
                HttpRequest reqLink = HttpRequest.newBuilder(URI.create(apiUrl + "/download"))
                        .timeout(Duration.ofSeconds(20))
                        .header("Api-Key", apiKey)
                        .header("User-Agent", userAgent)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();

                log.debug("req={}",reqLink);
                HttpResponse<String> linkRes = http.send(reqLink, HttpResponse.BodyHandlers.ofString());
                if (linkRes.statusCode() != 200) {
                    log.warn("[opensubs] /download failed: status={} body={}", linkRes.statusCode(), linkRes.body());
                    return Optional.empty();
                }
                JsonNode linkJson = om.readTree(linkRes.body());
                url = linkJson.path("link").asText("");
                if (url.isBlank()) {
                    log.warn("[opensubs] /download returned no link: {}", linkRes.body());
                    return Optional.empty();
                }
                log.debug("[opensubs] obtained temp download link for file_id={}", hit.fileId());
            }

            HttpRequest reqFile = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(45))
                    .header("Api-Key", apiKey)
                    .header("User-Agent", userAgent)
                    .GET()
                    .build();

            HttpResponse<Path> res = http.send(reqFile, HttpResponse.BodyHandlers.ofFile(tmp));
            if (res.statusCode() != 200) {
                log.warn("[opensubs] file GET failed: status={} url={}", res.statusCode(), url);
                Files.deleteIfExists(tmp);
                return Optional.empty();
            }
            log.info("[opensubs] downloaded {}", tmp.getFileName());
            return Optional.of(tmp);

        } catch (Exception e) {
            log.error("[opensubs] download error", e);
            return Optional.empty();
        }
    }

    // ------------ internals ------------
    private List<SubtitleHit> doSearch(TreeMap<String, String> params, String label) throws Exception {
        String qs = toQueryString(params);
        String url = apiUrl + "/subtitles" + (qs.isEmpty() ? "" : "?" + qs);

        log.debug("[opensubs] [{}] GET {}", label, url);
        log.debug("[opensubs] [{}] Headers -> User-Agent='{}', Api-Key='{}'", label, userAgent, mask(apiKey));

        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .header("Api-Key", apiKey)
                .header("User-Agent", userAgent)
                .header("Accept", "application/json")
                .GET()
                .build();

        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        int code = res.statusCode();
        if (code != 200) {
            log.warn("[opensubs] [{}] HTTP {}. Body(800): {}", label, code, snippet(res.body(), 800));
            return List.of();
        }

        String body = res.body();
        JsonNode root = om.readTree(body);
        JsonNode data = root.path("data");
        if (!data.isArray() || data.size() == 0) {
            log.info("[opensubs] [{}] 0 resultados. URL={}, Body(1200): {}", label, url, snippet(body, 1200));
            return List.of();
        }

        List<SubtitleHit> out = new ArrayList<>();
        for (JsonNode item : data) {
            JsonNode attr = item.path("attributes");
            String subtitleId = attr.path("subtitle_id").asText("");
            String lang = attr.path("language").asText("").toLowerCase(Locale.ROOT);
            if (lang.isBlank()) {
                continue;
            }

            String downloadUrl = attr.path("download_url").asText(""); // often missing in v1
            String ext = "srt";
            long fileId = 0L;

            JsonNode files = attr.path("files");
            if (files.isArray() && files.size() > 0) {
                JsonNode f0 = files.get(0);
                // sometimes present:
                String fe = f0.path("file_extension").asText("");
                if (!fe.isBlank()) {
                    ext = fe;
                } else {
                    // try to guess from filename
                    String fn = f0.path("file_name").asText("");
                    int dot = fn.lastIndexOf('.');
                    if (dot > 0 && dot < fn.length() - 1) {
                        String guess = fn.substring(dot + 1).toLowerCase(Locale.ROOT);
                        if (guess.matches("srt|vtt|ass|ssa|sub")) {
                            ext = guess;
                        }
                    }
                }
                fileId = f0.path("file_id").asLong(0L);
            }

            // accept results that have either a direct url OR a file_id
            if (!downloadUrl.isBlank() || fileId > 0) {
                out.add(new SubtitleHit(lang, ext, downloadUrl, fileId,subtitleId));
            }
        }
        log.info("[opensubs] parsed {} usable hits (kept items with download_url OR file_id)", out.size());
        return out;
    }

    private static void copyLangs(List<String> langs, TreeMap<String, String> params) {
        if (langs == null || langs.isEmpty()) {
            return;
        }
        List<String> normalized = langs.stream()
                .filter(Objects::nonNull)
                .map(s -> s.toLowerCase(Locale.ROOT))
                .sorted()
                .collect(Collectors.toList());
        params.put("languages", String.join(",", normalized));
    }

    private TreeMap<String, String> buildParams(
            String filename, String title, Integer year,
            String imdbId, String tmdbId,
            String moviehash, Long moviebytesize,
            List<String> langs) {
        TreeMap<String, String> params = new TreeMap<>();
        copyLangs(langs, params);

        if (notBlank(imdbId)) {
            params.put("imdb_id", stripZeros(imdbId));
        } else if (notBlank(tmdbId)) {
            params.put("tmdb_id", stripZeros(tmdbId));
        } else if (moviehash != null && moviehash.length() == 16) {
            params.put("moviehash", moviehash.toLowerCase(Locale.ROOT));
            if (moviebytesize != null && moviebytesize > 0) {
                params.put("moviebytesize", String.valueOf(moviebytesize));
            }
            if (notBlank(filename)) {
                params.put("query", filename.toLowerCase(Locale.ROOT));
            }
        } else {
            String q = ((title == null) ? "" : title) + ((year == null) ? "" : " " + year);
            params.put("query", q.trim().toLowerCase(Locale.ROOT));
            if (year != null) {
                params.put("year", String.valueOf(year));
            }
        }

        params.put("machine_translated", "exclude");
        return params;
    }

    private static String fromFileName(String filename) {
        if (filename == null) {
            return "";
        }
        int dot = filename.lastIndexOf('.');
        return (dot > 0 ? filename.substring(0, dot) : filename);
    }

    private static String cleanTitle(String s) {
        if (s == null) {
            return "";
        }
        String t = s.toLowerCase(Locale.ROOT);
        t = t.replace('_', ' ');
        // quita etiquetas comunes
        t = t.replaceAll("\\[(?:.*?)\\]", " "); // [2160p], [BR], etc
        t = t.replaceAll(
                "\\b(uhd|hdr10|dv|vision|remux|blu[- ]?ray|webrip|web[- ]?dl|h\\.?265|x265|av1|dts[- ]?hd|ma|7\\.1|5\\.1|truehd|atmos)\\b",
                " ");
        t = t.replaceAll("\\s+", " ").trim();
        return t;
    }

    // helpers
    private static String stripZeros(String s) {
        return s.replaceFirst("^0+(?!$)", "");
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String toQueryString(SortedMap<String, String> params) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (var e : params.entrySet()) {
            if (!first) {
                sb.append('&');
            }
            first = false;
            sb.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
        }
        return sb.toString();
    }

    private static String snippet(String s, int max) {
        return (s == null) ? "" : (s.length() <= max ? s : s.substring(0, max) + "…");
    }

    private static String mask(String s) {
        if (s == null || s.isBlank()) {
            return "(vacío)";
        }
        return s.length() <= 6 ? "****" + s.charAt(s.length() - 1)
                : s.substring(0, 3) + "****" + s.substring(s.length() - 3);
    }
}
