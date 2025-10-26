package com.czunigag.mediaserver.adapters.ffmpeg;

public interface FfmpegCapabilities {
    record Caps(boolean nvenc, boolean scaleCuda) {}
    Caps detect(String ffmpegPath);
}
