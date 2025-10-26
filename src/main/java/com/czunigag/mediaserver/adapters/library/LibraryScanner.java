package com.czunigag.mediaserver.adapters.library;


import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
 import java.util.regex.Pattern;

 import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.czunigag.mediaserver.adapters.ffmpeg.FfprobeAdapter;
import com.czunigag.mediaserver.adapters.persistence.MediaEntity;
import com.czunigag.mediaserver.adapters.persistence.MediaRepository;
import com.czunigag.mediaserver.adapters.persistence.MovieEntity;
import com.czunigag.mediaserver.adapters.persistence.MovieRepository;

import lombok.RequiredArgsConstructor;

@Service @RequiredArgsConstructor
public class LibraryScanner {
  
  private final MediaRepository mediaRepo; private final MovieRepository movieRepo; 
  private final FfprobeAdapter ffprobe;

  @Value("${app.libraryDir}") String libraryDir;

  public int scanNow() throws IOException {
    final Path root = Path.of(libraryDir);
    final var count = new AtomicInteger(0);
    Files.walk(root).filter(this::isVideo).forEach(p -> {
      if (mediaRepo.findByPath(p.toString()).isPresent()) return;

      var ty = parseTitleYear(p.getParent().getFileName().toString());
      var movie = new MovieEntity(); movie.setTitle(ty.title()); movie.setYear(ty.year());
      movie = movieRepo.save(movie);

      var info = ffprobe.probe(p);
      var m = new MediaEntity();
      m.setMovie(movie); m.setPath(p.toString());
      m.setContainer(info.container()); m.setVCodec(info.vCodec()); m.setACodec(info.aCodec());
      m.setWidth(info.width()); m.setHeight(info.height());
      m.setDurationSec(info.durationSec()); m.setSizeBytes(info.sizeBytes());
      mediaRepo.save(m);
      count.incrementAndGet();
    });
    return count.get();
  }

  private boolean isVideo(Path p){
    return Files.isRegularFile(p) && p.getFileName().toString().toLowerCase().matches(".*\\.(mkv|mp4|m4v)$");
  }

  private record TY(String title, Integer year){}
  private TY parseTitleYear(String folder){
    var m = Pattern.compile("^(.*)\\s*\\((\\d{4})\\)$").matcher(folder);
    return m.find()? new TY(m.group(1), Integer.valueOf(m.group(2))) : new TY(folder, null);
  }
}