package com.czunigag.mediaserver.core.subtitles;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

public interface SubtitleProvider {
  List<SubtitleHit> search(
      String filename, String title, Integer year,
      String imdbId, String tmdbId,
      String moviehash, Long moviebytesize,
      List<String> langs
  );

  Optional<Path> downloadTo(Path outDir, SubtitleHit hit);
}