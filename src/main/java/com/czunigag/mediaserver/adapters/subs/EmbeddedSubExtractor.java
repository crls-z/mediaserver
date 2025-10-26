package com.czunigag.mediaserver.adapters.subs;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

/**
 * Extracts embedded subtitle tracks from an MKV using mkvmerge/mkvextract.
 * Text subs (SRT/ASS) -> convert to VTT via ffmpeg.
 * PGS/SUP -> OCR with SubtitleEdit CLI -> SRT -> VTT.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class EmbeddedSubExtractor {

  @Value("${tools.mkvmergeBinary:mkvmerge}")     String mkvmerge;
  @Value("${tools.mkvextractBinary:mkvextract}") String mkvextract;
  @Value("${tools.subtitleEditBinary:}")         String subtitleEdit; // optional
  @Value("${app.ffmpegBinary:ffmpeg}")           String ffmpeg;

  private final ObjectMapper om = new ObjectMapper();

  /** Try to extract preferred languages. Returns list of language codes produced (e.g. ["en","es"]). */
  public List<String> extractPreferred(Path mkv, Path outDir, List<String> preferredLangs) {
    try {
      Files.createDirectories(outDir);
      var tracks = listSubtitleTracks(mkv);
      if (tracks.isEmpty()) {
        log.info("[subs] no embedded subtitle tracks in {}", mkv.getFileName());
        return List.of();
      }

      // normalize prefs
      List<String> prefs = preferredLangs == null ? List.of()
          : preferredLangs.stream().filter(Objects::nonNull)
            .map(s -> s.toLowerCase(Locale.ROOT))
            .distinct().toList();

      // sort by: language preference index, then prefer TEXT over PGS
      var sorted = tracks.stream()
          .sorted(Comparator
              .comparingInt((Track t) -> indexIn(prefs, t.lang))
              .thenComparingInt(t -> t.kind == Kind.TEXT ? 0 : 1))
          .toList();

      // keep only the first (best) track per language
      var bestByLang = new java.util.LinkedHashMap<String, Track>();
      for (Track t : sorted) {
        if (!prefs.isEmpty() && !prefs.contains(t.lang)) continue; // if prefs given, restrict set
        bestByLang.putIfAbsent(t.lang, t);
      }
      // if no prefs at all, still avoid extracting every language twice — keep best per lang
      if (prefs.isEmpty() && bestByLang.isEmpty()) {
        // fallback: choose all languages, but still one per language
        for (Track t : sorted) bestByLang.putIfAbsent(t.lang, t);
      }

      List<String> produced = new ArrayList<>();
      for (var entry : bestByLang.entrySet()) {
        String lang = entry.getKey();
        Track t = entry.getValue();

        Path vtt = outDir.resolve(lang + ".vtt");
        if (existsNonEmpty(vtt)) { produced.add(lang); continue; }

        // unique temp names per track id to avoid collisions/locks
        String base = "x_" + lang + "_t" + t.id;
        Path extracted = null;
        try {
          extracted = extractTrack(mkv, t, outDir, base);
          if (extracted == null) continue;

          boolean ok = true;
          if (t.kind == Kind.TEXT) {
            //ok = convertToVtt(extracted, vtt);
          } else {
            // PGS -> OCR (SRT) -> VTT
           // Path srt = outDir.resolve(base + ".srt");
            //ok = ocrSupToSrt(extracted, srt) && convertToVtt(srt, vtt);
            //safeDelete(srt);
          }
          if (ok) produced.add(lang);
        } finally {
          //safeDelete(extracted);
          log.info("finished");
        }
      }

      return produced.stream().distinct().toList();
    } catch (Exception e) {
      log.warn("[subs] embedded extract failed for {}: {}", mkv.getFileName(), e.toString(), e);
      return List.of();
    }
  }



  // ===== internals =====

  private enum Kind { TEXT, PGS }

  private record Track(int id, String lang, Kind kind, String codec) {}

  @SneakyThrows
  private List<Track> listSubtitleTracks(Path mkv) {
    // mkvmerge -J outputs JSON — easiest to parse reliably
    ExecResult r = exec(
        List.of(mkvmerge, "-J", mkv.toString()),
        mkv.getParent(),
        Duration.ofSeconds(30)
    );

    if (r.exit != 0) {
      log.warn("[subs] mkvmerge failed (exit {}): {}", r.exit, r.err);
      return List.of();
    }
    if (r.out.isBlank()) {
      log.warn("[subs] mkvmerge produced no JSON. stderr: {}", r.err);
      return List.of();
    }

    try {
      JsonNode root = om.readTree(r.out);
      var tracks = root.path("tracks");
      if (!tracks.isArray()) {
        log.warn("[subs] mkvmerge JSON missing 'tracks' array");
        return List.of();
      }

      List<Track> out = new ArrayList<>();
      for (JsonNode tr : tracks) {
        if (!"subtitles".equalsIgnoreCase(tr.path("type").asText())) continue;
        int id = tr.path("id").asInt(-1);
        String lang = tr.path("properties").path("language_ietf").asText("")
                        .toLowerCase(Locale.ROOT);
        if (lang.isBlank()) {
          lang = tr.path("properties").path("language").asText("und").toLowerCase(Locale.ROOT);
        }
        String codec = tr.path("codec").asText(""); // e.g. "SubRip/SRT", "ASS", "HDMV PGS"
        Kind kind = codec.toLowerCase(Locale.ROOT).contains("pgs") ? Kind.PGS : Kind.TEXT;
        out.add(new Track(id, lang2(lang), kind, codec));
      }
      log.info("[subs] mkvmerge tracks found: {}", out);
      return out;
    } catch (Exception parse) {
      log.warn("[subs] mkvmerge JSON parse error: {}", parse.toString());
      log.debug("[subs] raw mkvmerge output:\n{}", r.out);
      return List.of();
    }
  }

  @SneakyThrows
  private Path extractTrack(Path mkv, Track t, Path outDir, String base) {
    String ext = t.kind == Kind.PGS ? "sup" :
                (t.codec.toLowerCase(Locale.ROOT).contains("ass") ? "ass" : "srt");
    Path tmp = outDir.resolve(base + "." + ext);

    var pb = new ProcessBuilder(
        mkvextract, "tracks",
        mkv.toString(),
        t.id + ":" + tmp.toString()
    ).redirectErrorStream(true);
    pb.directory(outDir.toFile());

    log.info("[subs] mkvextract track {} ({}, {}) → {}", t.id, t.lang, t.codec, tmp.getFileName());
    var proc = pb.start();
    pipeLog(proc, "[mkvextract]");

    long to = getTimeout("subs.exec.timeout.mkvextract", 300);
    boolean finished = proc.waitFor(to, TimeUnit.SECONDS);
    if (!finished) {
      proc.destroyForcibly();
      log.warn("[subs] mkvextract timed out after {}s (track {})", to, t.id);
      safeDelete(tmp);
      return null;
    }
    int code = proc.exitValue();
    if (code != 0) {
      log.warn("[subs] mkvextract exit={} (track {})", code, t.id);
      safeDelete(tmp);
      return null;
    }
    if (!existsNonEmpty(tmp)) {
      log.warn("[subs] mkvextract created empty file: {}", tmp.getFileName());
      return null;
    }
    log.info("[subs] mkvextract OK → {}", tmp.getFileName());
    return tmp;
  }


  private boolean ocrSupToSrt(Path sup, Path srt) {
    if (subtitleEdit == null || subtitleEdit.isBlank()) {
      log.warn("[subs] SubtitleEdit path not configured; cannot OCR {}", sup.getFileName());
      return false;
    }
    try {
      // SE 4.0.13 CLI: no language flag – use /ocrengine:tesseract only
      var pb = new ProcessBuilder(
          subtitleEdit, "/convert", sup.toString(), "srt", "/ocrengine:tesseract",
          "/outputfilename:" + srt.getFileName().toString(),
          "/outputfolder:" + srt.getParent().toString(),
          "/overwrite"
      ).redirectErrorStream(true);
      pb.directory(srt.getParent().toFile());

      log.info("[subs] OCR PGS → SRT {} → {}", sup.getFileName(), srt.getFileName());
      var proc = pb.start();
      pipeLog(proc, "[subtitleedit]");

      long to = getTimeout("subs.exec.timeout.ocr", 4300);
      boolean finished = proc.waitFor(to, TimeUnit.SECONDS);
      if (!finished) {
        proc.destroyForcibly();
        log.warn("[subs] SubtitleEdit OCR timed out after {}s (file {})", to, sup.getFileName());
        safeDelete(srt);
        return false;
      }
      int code = proc.exitValue();
      if (code != 0) {
        log.warn("[subs] SubtitleEdit OCR failed (exit {}), file {}", code, sup.getFileName());
        safeDelete(srt);
        return false;
      }
      return existsNonEmpty(srt);
    } catch (Exception e) {
      log.warn("[subs] SubtitleEdit OCR error: {}", e.toString(), e);
      safeDelete(srt);
      return false;
    }
  }



  private boolean convertToVtt(Path in, Path vtt) {
    try {
      var pb = new ProcessBuilder(
          ffmpeg, "-hide_banner","-loglevel","error","-y",
          "-i", in.toString(),
          vtt.toString()
      ).redirectErrorStream(true);
      pb.directory(vtt.getParent().toFile());

      log.info("[subs] ffmpeg → VTT {} → {}", in.getFileName(), vtt.getFileName());
      var proc = pb.start();
      pipeLog(proc, "[ffmpeg]");
      boolean finished = proc.waitFor(120, TimeUnit.SECONDS);
      if (!finished) {
        proc.destroyForcibly();
        log.warn("[subs] ffmpeg vtt convert timed out for {}", in.getFileName());
        return false;
      }
      if (proc.exitValue() != 0) {
        log.warn("[subs] ffmpeg vtt convert exit={} for {}", proc.exitValue(), in.getFileName());
        return false;
      }
      return existsNonEmpty(vtt);
    } catch (Exception e) {
      log.warn("[subs] ffmpeg vtt convert failed: {}", e.toString(), e);
      return false;
    }
  }

  // ---- process runner with rich diagnostics ----
  private static final ExecutorService EXEC = Executors.newCachedThreadPool(r -> {
    Thread t = new Thread(r, "proc-io"); t.setDaemon(true); return t;
  });

  private record ExecResult(int exit, String out, String err) {}

  private ExecResult exec(List<String> cmd, Path workDir, Duration timeout) {
    try {
      String path = System.getenv("PATH");
      log.info("[exec] {}", String.join(" ", cmd));
      log.debug("[exec] workdir={}", workDir);
      log.debug("[exec] PATH={}", path);
      // Also log which binary we’re using if it’s the first arg:
      try {
        Path bin = Path.of(cmd.get(0));
        log.info("[exec] using binary: {}", bin);
      } catch (Exception ignore) {}

      ProcessBuilder pb = new ProcessBuilder(cmd);
      if (workDir != null) pb.directory(workDir.toFile());

      Process p = pb.start();

      Future<String> outF = EXEC.submit(() -> readAll(p.getInputStream()));
      Future<String> errF = EXEC.submit(() -> readAll(p.getErrorStream()));

      boolean finished = p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
      if (!finished) {
        p.destroyForcibly();
        return new ExecResult(124, "", "timeout after " + timeout.toSeconds() + "s");
      }

      int code = p.exitValue();
      String out = safeGet(outF);
      String err = safeGet(errF);

      if (!err.isBlank()) log.debug("[exec:stderr]\n{}", err);
      if (!out.isBlank()) log.debug("[exec:stdout]\n{}", shorten(out));

      return new ExecResult(code, out, err);
    } catch (Exception e) {
      return new ExecResult(127, "", e.toString());
    }
  }

  private static String readAll(java.io.InputStream is) throws Exception {
    try (var r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
      StringBuilder sb = new StringBuilder();
      String line;
      while ((line = r.readLine()) != null) sb.append(line).append('\n');
      return sb.toString();
    }
  }

  private static String safeGet(Future<String> f) {
    try { return f.get(1, TimeUnit.SECONDS); }
    catch (Exception e) { return ""; }
  }

  private static String shorten(String s) {
    if (s == null) return "";
    s = s.strip();
    if (s.length() <= 4000) return s;
    return s.substring(0, 4000) + " [..truncated..]";
    // (tune 4000 as you like)
  }

  private static void pipeLog(Process p, String prefix) {
    new Thread(() -> {
      try (var r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
        String line; while ((line = r.readLine()) != null) {
          if (!line.isBlank()) log.debug("{} {}", prefix, line);
        }
      } catch (Exception ignore) {}
    }, "log-" + prefix).start();
  }

  private static boolean existsNonEmpty(Path p) {
    try { return Files.exists(p) && Files.size(p) > 16; } catch (Exception e) { return false; }
  }

  private static void safeDelete(Path p) {
    try { if (p != null) Files.deleteIfExists(p); } catch (Exception ignore) {}
  }

  private static int indexIn(List<String> list, String v) {
    int i = list.indexOf(v); return i < 0 ? Integer.MAX_VALUE : i;
  }

  // normalize 3-letter to 2-letter for common langs
  private static String lang2(String code) {
    String c = code == null ? "und" : code.toLowerCase(Locale.ROOT);
    return switch (c) {
      case "eng" -> "en";
      case "spa" -> "es";
      case "por" -> "pt";
      case "fra" -> "fr";
      case "ita" -> "it";
      case "deu", "ger" -> "de";
      case "jpn" -> "ja";
      case "kor" -> "ko";
      case "zho", "chi" -> "zh";
      default -> c;
    };
  }

  private static long getTimeout(String key, long defSeconds) {
    try {
      String v = System.getProperty(key);
      if (v == null) v = System.getenv(key.replace('.', '_').toUpperCase(Locale.ROOT));
      if (v == null) return defSeconds;
      return Long.parseLong(v);
    } catch (Exception ignore) {
      return defSeconds;
    }
  }
}