package com.czunigag.mediaserver.adapters.ffmpeg;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.czunigag.mediaserver.adapters.persistence.MediaRepository;

import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;

@Service
@RequiredArgsConstructor
public class HlsService {

  @Value("${app.ffmpegBinary}") String ffmpeg;
  @Value("${app.hlsOutputDir}") String hlsRoot;

  private final MediaRepository mediaRepo;
  private final ConcurrentHashMap<Long, Process> running = new ConcurrentHashMap<>();
  private volatile Boolean qsvAvailable = null;

  @SneakyThrows
  public String ensureHls(long mediaId) {
    var media = mediaRepo.findById(mediaId).orElseThrow();

    if (!Files.exists(Path.of(media.getPath()))) {
      throw new IllegalStateException("Input file not found: " + media.getPath());
    }

    if (media.getHlsMaster() != null && Files.exists(Path.of(media.getHlsMaster()))) {
      return toRelative(media.getHlsMaster());
    }

    String safeBase = (media.getMovie().getTitle() + "_" + media.getMovie().getYear())
        .replaceAll("[^a-zA-Z0-9._-]+","_");
    Path out = Path.of(hlsRoot).resolve(safeBase);
    Path v0 = out.resolve("v0"); // 4K
    Path v1 = out.resolve("v1"); // 1080p
    Files.createDirectories(v0);
    Files.createDirectories(v1);

    deleteIfExists(v0.resolve("stream.m3u8"));
    deleteIfExists(v1.resolve("stream.m3u8"));
    deleteIfExists(out.resolve("master.m3u8"));

    Path masterPath = out.resolve("master.m3u8");
    media.setHlsMaster(masterPath.toString());
    mediaRepo.save(media);

    var existing = running.get(mediaId);
    if (existing != null && existing.isAlive()) {
      return toRelative(masterPath.toString());
    }

    boolean hasAudio = media.getACodec() != null && !media.getACodec().isBlank();
    boolean useQsv  = isQsvAvailable();

    // --- Strategy ladder ---
    // 1) QSV both renditions (fast, simple)
    // 2) QSV with 4K copy + 1080p transcode (very fast if source is already H.264 4:2:0 8-bit)
    // 3) Software x264 both
    // 4) Software 4K copy + 1080p x264
    Process proc = null;
    LogBuffer log = null;

    // 1) QSV encode both
    proc = startFfmpeg(media.getPath(), out, hasAudio, /*useQsv*/ useQsv, /*fallbackAudio*/ false, /*copy4k*/ false);
    log = attachLogger(proc, mediaId);
    if (!awaitPlaylistReady(v0.resolve("stream.m3u8"), v1.resolve("stream.m3u8"),
        Duration.ofSeconds(60), proc, log)) {

      safeDestroy(proc);

      // 2) QSV + 4K copy hybrid
      if (useQsv) {
        proc = startFfmpeg(media.getPath(), out, hasAudio, /*useQsv*/ true, /*fallbackAudio*/ false, /*copy4k*/ true);
        log = attachLogger(proc, mediaId);
        if (!awaitPlaylistReady(v0.resolve("stream.m3u8"), v1.resolve("stream.m3u8"),
            Duration.ofSeconds(60), proc, log)) {
          safeDestroy(proc);
        } else {
          running.put(mediaId, proc);
          spawnWaiter(mediaId, proc);
          return toRelative(masterPath.toString());
        }
      }

      // 3) Software both (AAC reencode for max compatibility)
      proc = startFfmpeg(media.getPath(), out, hasAudio, /*useQsv*/ false, /*fallbackAudio*/ true, /*copy4k*/ false);
      log = attachLogger(proc, mediaId);
      if (!awaitPlaylistReady(v0.resolve("stream.m3u8"), v1.resolve("stream.m3u8"),
          Duration.ofSeconds(60), proc, log)) {
        safeDestroy(proc);

        // 4) Software hybrid copy 4K + x264 1080p
        proc = startFfmpeg(media.getPath(), out, hasAudio, /*useQsv*/ false, /*fallbackAudio*/ true, /*copy4k*/ true);
        log = attachLogger(proc, mediaId);
        if (!awaitPlaylistReady(v0.resolve("stream.m3u8"), v1.resolve("stream.m3u8"),
            Duration.ofSeconds(60), proc, log)) {
          safeDestroy(proc);
          throw new IllegalStateException("FFmpeg failed to generate HLS playlists.\nLast log lines:\n" + log.tail());
        }
      }
    }

    running.put(mediaId, proc);
    spawnWaiter(mediaId, proc);
    return toRelative(masterPath.toString());
  }

  // ----- FFmpeg invocation -----

  private Process startFfmpeg(String inputPath, Path out, boolean hasAudio, boolean useQsv, boolean fallbackAudio, boolean copy4k) throws IOException {
    var cmd = new ArrayList<String>();
    cmd.add(ffmpeg);
    cmd.add("-hide_banner");
    cmd.add("-loglevel"); cmd.add("warning");
    cmd.add("-y");

    cmd.add("-analyzeduration"); cmd.add("5M");
    cmd.add("-probesize");       cmd.add("5M");

    if (useQsv) {
      // QSV init (works on Intel UHD 620 if device is exposed to container)
      cmd.add("-hwaccel"); cmd.add("qsv");
      cmd.add("-init_hw_device"); cmd.add("qsv=hw");
      cmd.add("-filter_hw_device"); cmd.add("hw");
    }

    cmd.add("-i"); cmd.add(inputPath);

    // Map video twice: v0 = 4K, v1 = 1080p
    cmd.add("-map"); cmd.add("0:v:0");
    cmd.add("-map"); cmd.add("0:v:0");

    if (hasAudio) {
      cmd.add("-map"); cmd.add("0:a:0");
      cmd.add("-map"); cmd.add("0:a:0");
    }

    // --- Video codecs per-variant ---
    if (copy4k) {
      // 4K: stream copy (requires Annex B for TS/HLS)
      cmd.add("-c:v:0"); cmd.add("copy");
      cmd.add("-bsf:v:0"); cmd.add("h264_mp4toannexb");
      // 1080p: encode
      if (useQsv) {
        cmd.add("-c:v:1"); cmd.add("h264_qsv");
        cmd.add("-global_quality:v:1"); cmd.add("21");     // ICQ (lower=better)
        cmd.add("-look_ahead:v:1");     cmd.add("1");
        cmd.add("-low_power:v:1");      cmd.add("1");      // UHD 620 likes low_power for realtime
        cmd.add("-async_depth");        cmd.add("4");
      } else {
        cmd.add("-c:v:1"); cmd.add("libx264");
        cmd.add("-preset:v:1"); cmd.add("veryfast");
        cmd.add("-threads:v:1"); cmd.add("0");
      }
    } else {
      // Encode both variants
      if (useQsv) {
        cmd.add("-c:v"); cmd.add("h264_qsv");
        cmd.add("-global_quality"); cmd.add("21");
        cmd.add("-look_ahead");     cmd.add("1");
        cmd.add("-low_power");      cmd.add("1");
        cmd.add("-async_depth");    cmd.add("4");
      } else {
        cmd.add("-c:v"); cmd.add("libx264");
        cmd.add("-preset"); cmd.add("veryfast");
        cmd.add("-threads"); cmd.add("0");
      }
    }

    // Always 8-bit 4:2:0 for wide compatibility
    cmd.add("-pix_fmt"); cmd.add("yuv420p");

    // --- Audio handling ---
    if (hasAudio) {
      if (fallbackAudio) {
        cmd.add("-c:a"); cmd.add("aac");
        cmd.add("-b:a"); cmd.add("192k");
      } else {
        cmd.add("-c:a"); cmd.add("copy"); // fast path; if incompatible, earlier strategy will fail & we fallback
      }
    }

    // --- Scaling ---
    // v0 is 4K (copy or encode); v1 is 1080p downscale
    if (copy4k) {
      if (useQsv) {
        cmd.add("-filter:v:1"); cmd.add("scale_qsv=w=1920:h=-2");
      } else {
        cmd.add("-filter:v:1"); cmd.add("scale=w=1920:h=-2");
      }
    } else {
      if (useQsv) {
        cmd.add("-filter:v:0"); cmd.add("scale_qsv=w=3840:h=-2");
        cmd.add("-filter:v:1"); cmd.add("scale_qsv=w=1920:h=-2");
      } else {
        cmd.add("-filter:v:0"); cmd.add("scale=w=3840:h=-2");
        cmd.add("-filter:v:1"); cmd.add("scale=w=1920:h=-2");
      }
    }

    // --- Bitrate ladders ---
    // 4K target
    cmd.add("-b:v:0");       cmd.add("16000k");
    cmd.add("-maxrate:v:0"); cmd.add("18000k");
    cmd.add("-bufsize:v:0"); cmd.add("24000k");
    // 1080p target
    cmd.add("-b:v:1");       cmd.add("8000k");
    cmd.add("-maxrate:v:1"); cmd.add("9000k");
    cmd.add("-bufsize:v:1"); cmd.add("12000k");

    // Gop/keyframes aligned to 6s segments (≈24fps * 6 = 144)
    cmd.add("-g"); cmd.add("144");
    cmd.add("-force_key_frames"); cmd.add("expr:gte(t,n_forced*6)");

    // Ignore subtitles
    cmd.add("-sn");

    // --- HLS muxing (relative paths; working dir = out) ---
    cmd.add("-var_stream_map");
    cmd.add(hasAudio ? "v:0,a:0 v:1,a:1" : "v:0 v:1");

    cmd.add("-hls_time");           cmd.add("6");
    cmd.add("-hls_playlist_type");  cmd.add("event"); // early & growing playlists
    cmd.add("-hls_flags");          cmd.add("independent_segments+append_list");
    cmd.add("-hls_list_size");      cmd.add("0");
    cmd.add("-start_number");       cmd.add("0");
    cmd.add("-master_pl_publish_rate"); cmd.add("5");

    cmd.add("-hls_segment_filename"); cmd.add("v%v/seg%05d.ts");
    cmd.add("-master_pl_name");       cmd.add("master.m3u8");
    cmd.add("-f");                    cmd.add("hls");
    cmd.add("v%v/stream.m3u8");

    System.out.println("[ffmpeg] CMD: " + String.join(" ", cmd));

    return new ProcessBuilder(cmd)
        .redirectErrorStream(true)
        .directory(out.toFile())
        .start();
  }

  // ----- Wait/log/utils -----

  private boolean awaitPlaylistReady(Path v0, Path v1, Duration timeout, Process p, LogBuffer log) {
    long hardWindow = timeout.toNanos();
    long lastProgress = System.nanoTime();
    long segCountLast = -1;

    Path v0dir = v0.getParent();
    Path v1dir = v1.getParent();

    while (true) {
      boolean v0Ready = fileExistsAndNonEmpty(v0);
      boolean v1Ready = fileExistsAndNonEmpty(v1);
      if (v0Ready || v1Ready) return true;

      long segCount = countSegments(v0dir) + countSegments(v1dir);
      if (segCount != segCountLast) {
        segCountLast = segCount;
        lastProgress = System.nanoTime();
      }

      // if ffmpeg died, fail fast
      try {
        int exit = p.exitValue();
        System.err.println("[ffmpeg] exited early with code " + exit);
        System.err.println(log.tail());
        return false;
      } catch (IllegalThreadStateException ignore) {}

      if (System.nanoTime() - lastProgress > hardWindow) return false;

      try { Thread.sleep(400); } catch (InterruptedException ignored) {}
    }
  }

  private long countSegments(Path dir) {
    if (dir == null || !Files.isDirectory(dir)) return 0;
    try (var s = Files.list(dir)) {
      return s.filter(p -> {
        String n = p.getFileName().toString();
        return n.startsWith("seg") && n.endsWith(".ts");
      }).count();
    } catch (IOException e) {
      return 0;
    }
  }

  private boolean fileExistsAndNonEmpty(Path p) {
    try { return Files.exists(p) && Files.size(p) > 0; }
    catch (IOException e) { return false; }
  }

  private LogBuffer attachLogger(Process proc, long mediaId) {
    LogBuffer buf = new LogBuffer(400);
    new Thread(() -> {
      try (var r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
        String line;
        while ((line = r.readLine()) != null) {
          buf.add(line);
          System.out.println("[ffmpeg][" + mediaId + "] " + line);
        }
      } catch (Exception ignored) {}
    }, "ffmpeg-log-" + mediaId).start();
    return buf;
  }

  private void spawnWaiter(long mediaId, Process proc) {
    new Thread(() -> {
      try { System.out.println("[ffmpeg][" + mediaId + "] exited with code " + proc.waitFor()); }
      catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
      finally { running.remove(mediaId); }
    }, "ffmpeg-wait-" + mediaId).start();
  }

  private void deleteIfExists(Path p) {
    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
  }

  private void safeDestroy(Process p) {
    try { p.destroy(); } catch (Exception ignored) {}
    try { p.destroyForcibly(); } catch (Exception ignored) {}
  }

  private String toRelative(String abs) {
    String root = Paths.get(hlsRoot).toAbsolutePath().toString().replace('\\','/');
    String norm = Paths.get(abs).toAbsolutePath().toString().replace('\\','/');
    return norm.replace(root + "/", "");
  }

  private boolean isQsvAvailable() {
    if (qsvAvailable != null) return qsvAvailable;
    try {
      List<String> probe = List.of(
          ffmpeg, "-hide_banner",
          "-init_hw_device","qsv=hw",
          "-f","lavfi","-i","color=size=16x16:rate=1",
          "-frames:v","1",
          "-c:v","h264_qsv",
          "-f","null","-"
      );
      Process p = new ProcessBuilder(probe).redirectErrorStream(true).start();
      boolean finished = p.waitFor(2500, java.util.concurrent.TimeUnit.MILLISECONDS);
      qsvAvailable = finished && p.exitValue() == 0;
    } catch (Exception e) {
      qsvAvailable = false;
    }
    System.out.println("[ffmpeg][probe] QSV available = " + qsvAvailable);
    return qsvAvailable;
  }

  private static final class LogBuffer {
    private final int cap;
    private final ArrayDeque<String> q = new ArrayDeque<>();
    LogBuffer(int cap) { this.cap = cap; }
    synchronized void add(String s) { q.addLast(s); if (q.size() > cap) q.removeFirst(); }
    synchronized String tail() {
      var sb = new StringBuilder();
      for (String s : q) sb.append(s).append('\n');
      return sb.toString();
    }
  }
}
