package com.czunigag.mediaserver.adapters.ffmpeg;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.czunigag.mediaserver.adapters.persistence.MediaRepository;
import com.czunigag.mediaserver.application.services.SubtitleService;

import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;

@Service
@RequiredArgsConstructor
public class HlsService {

  @Value("${app.ffmpegBinary:ffmpeg}") String ffmpeg;
  @Value("${app.hlsOutputDir}") String hlsRoot;

  private final MediaRepository mediaRepo;

  private final FfmpegCapabilities probe = new FfmpegCapabilitiesImpl();
  private final FfmpegCommandBuilder builder = new FfmpegCommandBuilderImpl();
  private final TranscodeRunner runner = new TranscodeRunner();

  private final ConcurrentHashMap<Long, Process> running = new ConcurrentHashMap<>();

  private final SubtitleService subtitleService;

  @SneakyThrows
  public String ensureHls(long mediaId) {
    var media = mediaRepo.findById(mediaId).orElseThrow();
    var input = Path.of(media.getPath());
    if (!Files.exists(input)) throw new IllegalStateException("Input file not found: "+input);

    String safeBase = (media.getMovie().getTitle()+"_"+media.getMovie().getYear()).replaceAll("[^a-zA-Z0-9._-]+","_");
    Path out = Path.of(hlsRoot).resolve(safeBase);
    Path v0 = out.resolve("v0"), v1 = out.resolve("v1");
    Files.createDirectories(v0); Files.createDirectories(v1);
    Path master = out.resolve("master.m3u8");

    if (media.getHlsMaster()!=null && Files.exists(Path.of(media.getHlsMaster()))) {
      var langs = subtitleService.ensureSidecars(
          media.getMovie().getTitle(),
          media.getMovie().getYear(),
          input,
          out
      );
      if (!langs.isEmpty()) {
        waitForMaster(master, Duration.ofSeconds(5)); // master should exist now, but be safe
        patchMasterForAudio(master);
        //patchMasterForSubs(master, langs);
      }
      return PathUtils.toRelative(hlsRoot, media.getHlsMaster());
    }
      
    PathUtils.deleteIfExists(v0.resolve("stream.m3u8"));
    PathUtils.deleteIfExists(v1.resolve("stream.m3u8"));
    PathUtils.deleteIfExists(master);

    media.setHlsMaster(master.toString());
    mediaRepo.save(media);

    var ex = running.get(mediaId);
    if (ex != null && ex.isAlive()) return PathUtils.toRelative(hlsRoot, master.toString());

    boolean hasAudio = media.getACodec()!=null && !media.getACodec().isBlank();
    var caps = probe.detect(ffmpeg);

    // Try NVENC first
    var args = builder.nvenc(ffmpeg, input.toString(), out, /*copyAudio*/ hasAudio, caps.scaleCuda());
    Process proc = runner.start(args, out);
    var log = runner.attachLogger(proc, mediaId);

    if (!runner.awaitFirstVariant(v0.resolve("stream.m3u8"), v1.resolve("stream.m3u8"),
        Duration.ofSeconds(60), proc, log)) {
      runner.safeDestroy(proc);
      // Software fallback
      args = builder.x264(ffmpeg, input.toString(), out, /*copyAudio*/ false);
      proc = runner.start(args, out);
      log = runner.attachLogger(proc, mediaId);
      if (!runner.awaitFirstVariant(v0.resolve("stream.m3u8"), v1.resolve("stream.m3u8"),
          Duration.ofSeconds(60), proc, log)) {
        runner.safeDestroy(proc);
        throw new IllegalStateException("FFmpeg failed. Last log lines:\n"+log.tail());
      }
    }

    running.put(mediaId, proc);
    runner.spawnWaiter(mediaId, proc, running);

    var langs = subtitleService.ensureSidecars(
        media.getMovie().getTitle(),
        media.getMovie().getYear(),
        input,
        out
    );
    if (!langs.isEmpty()) {
      waitForMaster(master, Duration.ofSeconds(5)); // master should exist now, but be safe
      patchMasterForAudio(master);
      //patchMasterForSubs(master, langs);
    }

    return PathUtils.toRelative(hlsRoot, master.toString());
  }

  private void waitForMaster(Path master, Duration timeout) {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      try { if (Files.exists(master) && Files.size(master) > 0) return; } catch (Exception ignore) {}
      try { Thread.sleep(150); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
    }
  }

  private void patchMasterForSubs(Path masterPath, java.util.List<String> langs) {
    try {
      var lines = Files.exists(masterPath)
          ? Files.readAllLines(masterPath)
          : new java.util.ArrayList<String>();

      // Add EXT-X-MEDIA lines for each language (idempotent)
      var existing = new java.util.HashSet<>(lines);
      for (String lang : langs) {
        String mediaLine = "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"" +
            prettyLang(lang) + "\",LANGUAGE=\"" + lang +
            "\",DEFAULT=NO,AUTOSELECT=YES,URI=\"subs/" + lang + ".vtt\"";
        if (!existing.contains(mediaLine)) {
          lines.add(mediaLine);
        }
      }

      // Ensure each variant advertises SUBTITLES="subs"
      for (int i = 0; i < lines.size(); i++) {
        String l = lines.get(i);
        if (l.startsWith("#EXT-X-STREAM-INF:") && !l.contains("SUBTITLES=\"subs\"")) {
          lines.set(i, l + (l.endsWith(",") ? "" : ",") + "SUBTITLES=\"subs\"");
        }
      }

      Files.writeString(masterPath, String.join(System.lineSeparator(), lines));
    } catch (Exception e) {
      System.err.println("[subs] patch master failed: " + e.getMessage());
    }
  }

    /**
   * Ensure each #EXT-X-STREAM-INF advertises audio presence.
   * Since renditions are muxed (video+audio in one .m3u8),
   * we only need to guarantee CODECS includes mp4a.40.2.
   */
  private void patchMasterForAudio(Path masterPath) {
    try {
      if (!Files.exists(masterPath)) return;
      var lines = Files.readAllLines(masterPath);
      boolean changed = false;

      for (int i = 0; i < lines.size(); i++) {
        String l = lines.get(i);
        if (l.startsWith("#EXT-X-STREAM-INF:")) {
          String lower = l.toLowerCase();

          // If no CODECS at all → add AVC + AAC
          if (!lower.contains("codecs=\"")) {
            String patched = l + (l.endsWith(",") ? "" : ",") +
                "CODECS=\"avc1.640028,mp4a.40.2\"";
            lines.set(i, patched);
            changed = true;
          }
          // If CODECS has avc1 but no mp4a → append mp4a.40.2
          else if (lower.contains("avc1") && !lower.contains("mp4a")) {
            int idx = l.indexOf("CODECS=\"");
            if (idx >= 0) {
              int end = l.indexOf('"', idx + 8);
              if (end > idx) {
                String codecs = l.substring(idx + 8, end);
                if (!codecs.toLowerCase().contains("mp4a")) {
                  codecs = codecs + ",mp4a.40.2";
                  String patched = l.substring(0, idx + 8) + codecs + l.substring(end);
                  lines.set(i, patched);
                  changed = true;
                }
              }
            }
          }
        }
      }

      if (changed) {
        Files.writeString(masterPath, String.join(System.lineSeparator(), lines));
      }
    } catch (Exception e) {
      System.err.println("[audio] patch master failed: " + e.getMessage());
    }
  }

  
  private static String prettyLang(String code) {
    return switch (code.toLowerCase()) {
      case "en" -> "English";
      case "es" -> "Español";
      case "pt" -> "Português";
      case "fr" -> "Français";
      case "it" -> "Italiano";
      case "de" -> "Deutsch";
      case "ja" -> "日本語";
      case "ko" -> "한국어";
      case "zh" -> "中文";
      default -> code;
    };
  }
}
