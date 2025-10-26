package com.czunigag.mediaserver.adapters.ffmpeg;

import java.nio.file.Path;
import java.util.List;

public interface FfmpegCommandBuilder {
    List<String> nvenc(String ffmpeg, String inputPath, Path out, boolean copyAudio, boolean useScaleCuda);
    List<String> x264(String ffmpeg, String inputPath, Path out, boolean copyAudio);
}
