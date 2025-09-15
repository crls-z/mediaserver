package com.czunigag.mediaserver.adapters.web;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.czunigag.mediaserver.adapters.ffmpeg.HlsService;
import com.czunigag.mediaserver.adapters.library.LibraryScanner;
import com.czunigag.mediaserver.adapters.persistence.MediaRepository;
import com.czunigag.mediaserver.adapters.persistence.MovieRepository;

import lombok.RequiredArgsConstructor;

@RestController 
@RequestMapping("/api/movies") 
@RequiredArgsConstructor
public class MovieController {

  private final MovieRepository movies; 
  private final MediaRepository media;
  private final LibraryScanner scanner; 
  private final HlsService hls;

  @GetMapping
  public List<Map<String, Object>> list(@RequestParam(required=false) String q){
    var list = (q==null||q.isBlank()) ? movies.findAll() : movies.search(q);
    return list.stream()
        .map(m -> Map.<String,Object>of(
            "id", m.getId(),
            "title", m.getTitle(),
            "year", m.getYear(),
            "hasMedia", !m.getMedia().isEmpty(),
            "hlsReady", m.getMedia().stream().anyMatch(md -> md.getHlsMaster()!=null)
        ))
        .toList();
  }

  @PostMapping("/scan")
  public Map<String,Object> scan() throws IOException {
    int added = scanner.scanNow();
    return Map.of("added", added);
  }

  @PostMapping("/{movieId}/prepare-hls")
  public Map<String,String> prepare(@PathVariable Long movieId){
    var first = media.findByMovie_Id(movieId).stream().findFirst().orElseThrow();
    var rel = hls.ensureHls(first.getId()); // e.g. "Inception_2010/master.m3u8"
    return Map.of("master", rel);
  }
}
