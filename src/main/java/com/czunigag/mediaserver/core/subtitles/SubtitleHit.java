package com.czunigag.mediaserver.core.subtitles;

public record SubtitleHit(
    String lang, 
    String ext, 
    String downloadUrl, 
    Long fileId,
    String subtitleId) 
    {}
