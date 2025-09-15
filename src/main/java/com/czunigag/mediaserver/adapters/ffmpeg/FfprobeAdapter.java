package com.czunigag.mediaserver.adapters.ffmpeg;

import java.nio.file.Path;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import lombok.SneakyThrows;

@Component
public class FfprobeAdapter {
  @Value("${app.ffprobeBinary}") String ffprobe;
  private final ObjectMapper om = new ObjectMapper();

  public record Info(String container, String vCodec, String aCodec,
                     int width, int height, int durationSec, long sizeBytes) {}

  @SneakyThrows
  public Info probe(Path p){
    Process proc = new ProcessBuilder(ffprobe, "-v","error",
      "-print_format","json","-show_format","-show_streams", p.toString())
      .redirectErrorStream(true).start();
    String json = new String(proc.getInputStream().readAllBytes());
    int code = proc.waitFor();
    if (code != 0) throw new IllegalStateException("ffprobe failed: " + code);

    JsonNode root = om.readTree(json);
    ObjectNode fmt = (ObjectNode) root.path("format");
    long sizeBytes = fmt.path("size").asLong(0);
    int durationSec = (int)Math.round(fmt.path("duration").asDouble(0));
    String container = fmt.path("format_name").asText("");

    ArrayNode streams = (ArrayNode) root.path("streams");
    JsonNode v = null, a = null;
    for (JsonNode s: streams) {
      String t = s.path("codec_type").asText();
      if (v==null && "video".equals(t)) v = s;
      else if (a==null && "audio".equals(t)) a = s;
    }
    String vCodec = v!=null? v.path("codec_name").asText("") : "";
    int width = v!=null? v.path("width").asInt(0) : 0;
    int height = v!=null? v.path("height").asInt(0) : 0;
    String aCodec = a!=null? a.path("codec_name").asText("") : "";

    return new Info(container, vCodec, aCodec, width, height, durationSec, sizeBytes);
  }
}
