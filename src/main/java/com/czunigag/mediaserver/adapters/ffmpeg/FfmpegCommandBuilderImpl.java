package com.czunigag.mediaserver.adapters.ffmpeg;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

public class FfmpegCommandBuilderImpl implements FfmpegCommandBuilder {

    @Override
    public List<String> nvenc(String ffmpeg, String in, Path out, boolean copyAudio, boolean useScaleCuda) {
        var cmd = new ArrayList<String>();
        cmd.add(ffmpeg);
        cmd.add("-hide_banner"); cmd.add("-loglevel"); cmd.add("warning"); cmd.add("-y");
        cmd.add("-analyzeduration"); cmd.add("30M"); cmd.add("-probesize"); cmd.add("30M");

        // ---- GPU DEVICE (Vulkan for libplacebo tonemap) ---------------------
        // We only init Vulkan when we plan to use libplacebo (useScaleCuda == true)
        if (useScaleCuda) {
            cmd.add("-init_hw_device");   cmd.add("vulkan=vk:0");
            cmd.add("-filter_hw_device"); cmd.add("vk");
        }

        // ---- INPUT -----------------------------------------------------------
        cmd.add("-i"); cmd.add(in);

        // ---- Stream maps (2 video, 2 audio) ---------------------------------
        cmd.add("-map"); cmd.add("0:v:0");
        cmd.add("-map"); cmd.add("0:v:0");
        cmd.add("-map"); cmd.add("0:a:m:language:eng?");
        cmd.add("-map"); cmd.add("0:a:m:language:spa?");

        // ---- Video encoding (NVENC – high quality VOD) ----------------------
        cmd.add("-c:v"); cmd.add("h264_nvenc");
        cmd.add("-preset"); cmd.add("p2");
        cmd.add("-tune"); cmd.add("hq");
        cmd.add("-multipass"); cmd.add("fullres");

        cmd.add("-profile:v:0"); cmd.add("high");
        cmd.add("-level:v:0");   cmd.add("5.1"); // 4K
        cmd.add("-profile:v:1"); cmd.add("high");
        cmd.add("-level:v:1");   cmd.add("5.0"); // 1080p

        cmd.add("-rc-lookahead"); cmd.add("32");
        cmd.add("-bf");           cmd.add("3");
        cmd.add("-b_ref_mode");   cmd.add("disabled");
        cmd.add("-refs");         cmd.add("2");
        cmd.add("-spatial-aq");   cmd.add("1");
        cmd.add("-aq-strength");  cmd.add("8");
        cmd.add("-temporal-aq");  cmd.add("1");
        cmd.add("-rc");           cmd.add("vbr");

        // Stamp SDR Rec.709 tags
        cmd.add("-color_primaries"); cmd.add("bt709");
        cmd.add("-color_trc");       cmd.add("bt709");
        cmd.add("-colorspace");      cmd.add("bt709");

        // ---- Tonemap + scale (Vulkan libplacebo when useScaleCuda==true) ----
        if (useScaleCuda) {
            // Upload->libplacebo (GPU tonemap+scale)->download back to system memory.
            // p010le input to libplacebo preserves precision for HDR; it also works for SDR inputs.
            String lp4k =
                "format=p010le," +  // keep 10-bit precision for HDR math
                "libplacebo=w=3840:h=-2:" +
                "tonemapping=hable:" +
                "gamut_mode=perceptual:" +
                "colorspace=bt709:" +
                "color_primaries=bt709:" +
                "color_trc=bt709:" +
                "range=tv," +
                "format=nv12";      // hand NV12 to NVENC
            String lp1080 =
                "format=p010le," +
                "libplacebo=w=1920:h=-2:" +
                "tonemapping=hable:" +
                "gamut_mode=perceptual:" +
                "colorspace=bt709:" +
                "color_primaries=bt709:" +
                "color_trc=bt709:" +
                "range=tv," +
                "format=nv12";

            cmd.add("-filter:v:0"); cmd.add(lp4k);
            cmd.add("-filter:v:1"); cmd.add(lp1080);
        } else {
            // CPU fallback (your original)
            String tonemap = "zscale=t=linear:npl=100,tonemap=hable," +
                             "zscale=t=bt709:m=bt709:p=bt709,format=yuv420p";
            cmd.add("-filter:v:0"); cmd.add(tonemap + ",scale=w=3840:h=-2");
            cmd.add("-filter:v:1"); cmd.add(tonemap + ",scale=w=1920:h=-2");
        }

        // ---- Bitrates per ladder (VBV) --------------------------------------
        cmd.add("-b:v:0");       cmd.add("12000k");
        cmd.add("-maxrate:v:0"); cmd.add("14000k");
        cmd.add("-bufsize:v:0"); cmd.add("21000k");
        cmd.add("-b:v:1");       cmd.add("6000k");
        cmd.add("-maxrate:v:1"); cmd.add("7500k");
        cmd.add("-bufsize:v:1"); cmd.add("12000k");

        // ---- GOP/keyframes aligned to ~6s segments --------------------------
        cmd.add("-fps_mode"); cmd.add("passthrough");
        cmd.add("-force_key_frames"); cmd.add("expr:gte(t,n_forced*6)");
        cmd.add("-forced-idr");       cmd.add("1");

        // ---- Audio encoding (5.1 AAC as you had it) -------------------------
        cmd.add("-c:a"); cmd.add("aac");
        cmd.add("-profile:a"); cmd.add("aac_low");
        cmd.add("-ac"); cmd.add("6");
        cmd.add("-b:a"); cmd.add("512k");
        cmd.add("-ar"); cmd.add("48000");
        cmd.add("-disposition:a:0"); cmd.add("default");
        cmd.add("-metadata:s:a:0");  cmd.add("language=eng");
        cmd.add("-metadata:s:a:1");  cmd.add("language=spa");

        // ---- HLS packaging ---------------------------------------------------
        cmd.add("-sn");
        cmd.add("-var_stream_map"); cmd.add("v:0,a:0,a:1 v:1,a:0,a:1");
        cmd.add("-hls_time"); cmd.add("6");
        cmd.add("-hls_playlist_type"); cmd.add("vod");
        cmd.add("-hls_flags"); cmd.add("independent_segments");
        cmd.add("-hls_list_size"); cmd.add("0");
        cmd.add("-start_number"); cmd.add("0");

        cmd.add("-max_muxing_queue_size"); cmd.add("2048");

        cmd.add("-hls_segment_filename"); cmd.add("v%v/seg%05d.ts");
        cmd.add("-master_pl_name"); cmd.add("master.m3u8");
        cmd.add("-f"); cmd.add("hls");
        cmd.add("v%v/stream.m3u8");

        return cmd;
    }

    @Override
    public List<String> x264(String ffmpeg, String in, Path out, boolean copyAudio) {
        var cmd = nvenc(ffmpeg, in, out, copyAudio, false);

        removeArgWithValue(cmd, "-preset");
        removeArgWithValue(cmd, "-tune");
        removeArgWithValue(cmd, "-multipass");
        removeArgWithValue(cmd, "-rc");
        removeArgWithValue(cmd, "-cq");
        removeArgWithValue(cmd, "-b_ref_mode");
        removeArgWithValue(cmd, "-spatial-aq");
        removeArgWithValue(cmd, "-temporal-aq");

        int idx = cmd.indexOf("h264_nvenc"); if (idx >= 0) cmd.set(idx, "libx264");

        int snIdx = cmd.indexOf("-sn");
        if (snIdx >= 0) { cmd.add(snIdx, "-pix_fmt"); cmd.add(snIdx + 1, "yuv420p"); }

        removeArgWithValue(cmd, "-rc");
        removeArgWithValue(cmd, "-cq");

        cmd.add("-preset"); cmd.add("veryslow");
        cmd.add("-crf");    cmd.add("18");
        cmd.add("-profile:v"); cmd.add("high");
        cmd.add("-level:v");   cmd.add("5.2");

        replace(cmd, "-filter:v:0", "zscale=t=linear:npl=100,tonemap=hable,zscale=t=bt709:m=bt709:p=bt709,format=yuv420p,scale=w=3840:h=-2");
        replace(cmd, "-filter:v:1", "zscale=t=linear:npl=100,tonemap=hable,zscale=t=bt709:m=bt709:p=bt709,format=yuv420p,scale=w=1920:h=-2");

        return cmd;
    }

    private void replace(List<String> cmd, String key, String value) {
        int i = cmd.indexOf(key);
        if (i >= 0 && i + 1 < cmd.size()) cmd.set(i + 1, value);
    }

    private void removeArgWithValue(List<String> cmd, String flag) {
        for (Iterator<String> it = cmd.iterator(); it.hasNext();) {
            String s = it.next();
            if (s.equals(flag) && it.hasNext()) {
                it.remove();
                it.next(); it.remove();
                break;
            }
        }
    }
}
