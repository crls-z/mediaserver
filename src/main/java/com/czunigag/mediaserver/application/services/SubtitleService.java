package com.czunigag.mediaserver.application.services;

import com.czunigag.mediaserver.adapters.subs.EmbeddedSubExtractor;
import com.czunigag.mediaserver.adapters.subs.OpenSubtitlesHasher;
import com.czunigag.mediaserver.core.subtitles.SubtitleHit;
import com.czunigag.mediaserver.core.subtitles.SubtitleProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class SubtitleService {

  private final SubtitleProvider provider;           
  private final EmbeddedSubExtractor embedded;        

  @Value("${subs.langs:eng,spa}") List<String> prefLangs;
  @Value("${app.subsOutputDir}") String subsRoot;
  @Value("${app.hlsOutputDir}") String hlsOut;
  @Value("${app.ffmpegBinary:ffmpeg}") String ffmpeg;

  public List<String> ensureSidecars(String title, Integer year, Path inputFile, Path hlsTitleDir) {
    try {
      var produced = new ArrayList<String>();

      // 1) Try embedded first
      Path subsDir = Path.of(hlsOut, safeBase(title, year), subsRoot);
      Files.createDirectories(subsDir);
      var preferred2 = prefLangs.stream()
          .map(s -> s.length() == 3 ? s : s) // keep as provided; extractor normalizes internally
          .collect(Collectors.toList());

      produced.addAll(embedded.extractPreferred(inputFile, subsDir, preferred2));

      // 2) If we still miss some languages, fall back to OpenSubtitles
      Set<String> missing = new LinkedHashSet<>(
          preferred2.stream()
              .map(s -> s.toLowerCase(Locale.ROOT).substring(0, Math.min(2, s.length())))
              .collect(Collectors.toList())
      );
      missing.removeAll(produced);

      /*if (!missing.isEmpty()) {
        var f = inputFile.toFile();
        String filename = f.getName();
        String hash = OpenSubtitlesHasher.movieHash(f);
        long size = f.length();

        var hits = provider.search(filename, title, year, null, null, hash, size, new ArrayList<>(missing));

        Map<String, SubtitleHit> best = new LinkedHashMap<>();
        for (String lang : missing) {
          hits.stream().filter(h -> h.lang().equalsIgnoreCase(lang)).findFirst()
              .ifPresent(h -> best.put(lang.toLowerCase(Locale.ROOT), h));
        }

        for (var e : best.entrySet()) {
          String lang = e.getKey();
          var hit = e.getValue();
          Path vtt = subsDir.resolve(lang + ".vtt");
          if (existsNonEmpty(vtt)) { produced.add(lang); continue; }

          var tmpOpt = provider.downloadTo(subsDir, hit);
          if (tmpOpt.isEmpty()) continue;

          var tmp = tmpOpt.get();
          try {
            if (hit.ext().equalsIgnoreCase("vtt")) {
              Files.move(tmp, vtt, StandardCopyOption.REPLACE_EXISTING);
            } else {
              new ProcessBuilder(ffmpeg, "-hide_banner","-loglevel","error","-y",
                  "-i", tmp.toString(), vtt.toString())
                  .inheritIO().start().waitFor();
              Files.deleteIfExists(tmp);
            }
            if (existsNonEmpty(vtt)) produced.add(lang);
          } catch (Exception ignore) { try { Files.deleteIfExists(tmp); } catch (Exception i) {} }
        }
      }*/

      linkOrCopy(subsDir, hlsTitleDir.resolve("subs"));
      return produced;
    } catch (Exception e) {
      System.err.println("[subs] ensureSidecars error: " + e.getMessage());
      return List.of();
    }
  }

  // ===== helpers (unchanged) =====
  private static boolean existsNonEmpty(Path p) {
    try { return Files.exists(p) && Files.size(p) > 32; } catch (Exception e) { return false; }
  }
  private static String safeBase(String title, Integer year) {
    return (title + "_" + (year==null?"":year)).replaceAll("[^a-zA-Z0-9._-]+","_");
  }
  private static void linkOrCopy(Path from, Path to) {
    try {
      if (Files.exists(to)) return;
      try { Files.createSymbolicLink(to, from); return; } catch (Exception ignore) {}
      Files.createDirectories(to);
      try (var s = Files.list(from)) {
        for (Path f : s.toList()) {
          Files.copy(f, to.resolve(f.getFileName().toString()), StandardCopyOption.REPLACE_EXISTING);
        }
      }
    } catch (Exception ignore) {}
  }
}