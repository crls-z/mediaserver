package com.czunigag.mediaserver.adapters.ffmpeg;

public class FfmpegCapabilitiesImpl implements FfmpegCapabilities{

    @Override
    public Caps detect(String ffmpeg) {
        boolean nvenc = false, scale = false;
        try {
            var p = new ProcessBuilder(ffmpeg, "-hide_banner", "-encoders")
                .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes());
            p.waitFor();
            nvenc = out.contains("h264_nvenc");
        } catch (Exception ignore) {}
        try {
            var p = new ProcessBuilder(ffmpeg, "-hide_banner", "-filters")
                .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes());
            p.waitFor();
            scale = out.contains(" scale_cuda ");
        } catch (Exception ignore) {}
        System.out.println("[ffmpeg][probe] NVENC="+nvenc+" scale_cuda="+scale);
        return new Caps(nvenc, scale);
    }

}
