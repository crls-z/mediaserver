package com.czunigag.mediaserver.adapters.ffmpeg;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public final class PathUtils {

    private PathUtils(){}

    public static void deleteIfExists(Path p){ try { Files.deleteIfExists(p);} catch(Exception ignore){} }

    public static String toRelative(String hlsRoot, String abs){
        String root = Paths.get(hlsRoot).toAbsolutePath().toString().replace('\\','/');
        String norm = Paths.get(abs).toAbsolutePath().toString().replace('\\','/');
        return norm.replace(root + "/", "");
  }
}
