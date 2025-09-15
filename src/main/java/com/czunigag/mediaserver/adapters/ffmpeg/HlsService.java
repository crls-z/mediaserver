package com.czunigag.mediaserver.adapters.ffmpeg;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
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

    // If already generated, return relative URL
    if (media.getHlsMaster() != null && Files.exists(Path.of(media.getHlsMaster()))) {
      return toRelative(media.getHlsMaster());
    }

    String safe = (media.getMovie().getTitle() + "_" + media.getMovie().getYear())
        .replaceAll("[^a-zA-Z0-9._-]+", "_");
    Path out = Path.of(hlsRoot).resolve(safe);
    Files.createDirectories(out.resolve("v0"));
    Files.createDirectories(out.resolve("v1"));

    Path masterPath = out.resolve("master.m3u8");
    String masterAbs = masterPath.toString();
    media.setHlsMaster(masterAbs);
    mediaRepo.save(media);

    // If a job is already running, just return the URL
    var existing = running.get(mediaId);
    if (existing != null && existing.isAlive()) {
      return toRelative(masterAbs);
    }

    // Seed a minimal master so the URL resolves immediately
    if (Files.notExists(masterPath)) {
      String master = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-STREAM-INF:BANDWIDTH=18000000,RESOLUTION=3840x2160
        v0/stream.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=1920x1080
        v1/stream.m3u8
        """;
      Files.writeString(masterPath, master);
    }

    boolean hasAudio = media.getACodec() != null && !media.getACodec().isBlank();
    boolean useQsv = isQsvAvailable();

    var cmd = new java.util.ArrayList<String>();
    cmd.add(ffmpeg);
    cmd.add("-y");

    if (useQsv) {
      cmd.add("-hwaccel"); cmd.add("qsv");
      cmd.add("-init_hw_device"); cmd.add("qsv=hw");
      cmd.add("-filter_hw_device"); cmd.add("hw");
    }

    cmd.add("-i"); cmd.add(media.getPath());

    // Map video twice (4K + 1080p)
    cmd.add("-map"); cmd.add("0:v:0");
    cmd.add("-map"); cmd.add("0:v:0");

    // Map audio twice (one per variant) if present
    if (hasAudio) {
      cmd.add("-map"); cmd.add("0:a:0");
      cmd.add("-map"); cmd.add("0:a:0");
    }

    // Codecs
    if (useQsv) {
      cmd.add("-c:v"); cmd.add("h264_qsv");
      cmd.add("-global_quality"); cmd.add("21");
      cmd.add("-look_ahead"); cmd.add("1");
    } else {
      cmd.add("-c:v"); cmd.add("h264"); // default ("medium") preset
    }
    if (hasAudio) { cmd.add("-c:a"); cmd.add("copy"); }

    // Scaling
    if (useQsv) {
      cmd.add("-filter:v:0"); cmd.add("scale_qsv=w=3840:h=-2");
      cmd.add("-filter:v:1"); cmd.add("scale_qsv=w=1920:h=-2");
    } else {
      cmd.add("-filter:v:0"); cmd.add("scale=w=3840:h=-2");
      cmd.add("-filter:v:1"); cmd.add("scale=w=1920:h=-2");
    }

    // Bitrates
    cmd.add("-b:v:0");       cmd.add("16000k");
    cmd.add("-maxrate:v:0"); cmd.add("18000k");
    cmd.add("-bufsize:v:0"); cmd.add("24000k");

    cmd.add("-b:v:1");       cmd.add("8000k");
    cmd.add("-maxrate:v:1"); cmd.add("9000k");
    cmd.add("-bufsize:v:1"); cmd.add("12000k");

    // Variant mapping (two rungs, each with its own audio if present)
    cmd.add("-var_stream_map");
    cmd.add(hasAudio ? "v:0,a:0 v:1,a:1" : "v:0 v:1");

    // HLS settings
    cmd.add("-sn");
    cmd.add("-hls_time");        cmd.add("6");
    cmd.add("-hls_playlist_type"); cmd.add("vod");
    cmd.add("-hls_flags");       cmd.add("independent_segments+split_by_time");
    cmd.add("-hls_list_size");   cmd.add("0");     // keep full list (VOD)
    cmd.add("-start_number");    cmd.add("0");     // start at seg00000.ts

    // Segment filename pattern (per variant)
    cmd.add("-hls_segment_filename");
    cmd.add(out.resolve("v%v/seg%05d.ts").toString());

    // Master + variant playlists
    cmd.add("-master_pl_name");  cmd.add("master.m3u8");
    cmd.add("-f");               cmd.add("hls");
    cmd.add(out.resolve("v%v/stream.m3u8").toString());

    // Run inside the movie folder so master.m3u8 is written there
    var builder = new ProcessBuilder(cmd)
        .redirectErrorStream(true)
        .directory(out.toFile());

    Process proc = builder.start();

    // Drain ffmpeg logs
    new Thread(() -> {
      try (var r = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
        String line;
        while ((line = r.readLine()) != null) {
          System.out.println("[ffmpeg][" + mediaId + "] " + line);
        }
      } catch (Exception ignored) {}
    }, "ffmpeg-log-" + mediaId).start();

    running.put(mediaId, proc);
    new Thread(() -> {
      try { System.out.println("[ffmpeg][" + mediaId + "] exited " + proc.waitFor()); }
      catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
      finally { running.remove(mediaId); }
    }, "ffmpeg-wait-" + mediaId).start();

    // return immediately; master already exists
    return toRelative(masterAbs);
  }

  private String toRelative(String abs) {
    String root = Paths.get(hlsRoot).toAbsolutePath().toString().replace('\\','/');
    String norm = Paths.get(abs).toAbsolutePath().toString().replace('\\','/');
    return norm.replace(root + "/", "");
  }

  private boolean isQsvAvailable() {
    if (qsvAvailable != null) return qsvAvailable;
    try {
      List<String> probeCmd = List.of(
        ffmpeg, "-hide_banner",
        "-init_hw_device","qsv=hw",
        "-f","lavfi","-i","color=size=16x16:rate=1",
        "-frames:v","1",
        "-c:v","h264_qsv",
        "-f","null","-"
      );
      Process p = new ProcessBuilder(probeCmd).redirectErrorStream(true).start();
      boolean finished = p.waitFor(
          Duration.ofSeconds(3).toMillis(),
          java.util.concurrent.TimeUnit.MILLISECONDS);
      qsvAvailable = (finished && p.exitValue()==0);
    } catch (Exception e) {
      qsvAvailable = false;
    }
    System.out.println("[ffmpeg][probe] QSV available = " + qsvAvailable);
    return qsvAvailable;
  }
}
