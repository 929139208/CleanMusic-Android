package com.example.musicplayer;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;

import java.util.Locale;
import java.util.Map;

/**
 * 真实音频规格探测（借鉴「诚实音质」思路）
 * 用 MediaExtractor 直接读音源轨道的格式/采样率/码率/声道，不靠文件名或接口标签猜。
 * 任何读取失败都返回 null，绝不影响正常播放。
 */
public class AudioSpec {
    public final String format;        // FLAC / MP3 / AAC / WAV ...
    public final int sampleRate;       // Hz，未知为 0
    public final int bitRate;          // bps，未知为 0
    public final int channels;         // 声道数，未知为 0
    public final int bitsPerSample;    // 位深，未知为 0（不编造）
    public final int tier;             // 0=标准 1=高清 2=无损，-1=未测出
    public final String line;          // 状态栏一行展示

    private AudioSpec(String format, int sampleRate, int bitRate,
                      int channels, int bitsPerSample, int tier, String line) {
        this.format = format;
        this.sampleRate = sampleRate;
        this.bitRate = bitRate;
        this.channels = channels;
        this.bitsPerSample = bitsPerSample;
        this.tier = tier;
        this.line = line;
    }

    /** 三档中文名，供「音质详情」弹窗做置灰判定 */
    public static String tierName(int tier) {
        switch (tier) {
            case 2: return "无损";
            case 1: return "高清";
            case 0: return "标准";
            default: return "未实测";
        }
    }

    /**
     * 探测音源真实规格。
     * @param ctx       Context
     * @param path      本地文件路径或 http 直链（与 uri 二选一）
     * @param uri       content:// Uri（与 path 二选一）
     * @param headers   在线直链防盗链请求头，可为 null
     */
    public static AudioSpec probe(Context ctx, String path, Uri uri,
                                  Map<String, String> headers) {
        MediaExtractor ex = new MediaExtractor();
        try {
            if (uri != null) {
                ex.setDataSource(ctx, uri, null);
            } else if (path != null && path.startsWith("http")) {
                if (Build.VERSION.SDK_INT >= 26 && headers != null && !headers.isEmpty()) {
                    ex.setDataSource(path, headers);
                } else {
                    ex.setDataSource(path);
                }
            } else if (path != null && !path.isEmpty()) {
                ex.setDataSource(path);
            } else {
                return null;
            }

            int count = ex.getTrackCount();
            for (int i = 0; i < count; i++) {
                MediaFormat mf = ex.getTrackFormat(i);
                String mime = mf.getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("audio/")) continue;

                int sr = 0, br = 0, ch = 0, bits = 0;
                try { sr = mf.getInteger(MediaFormat.KEY_SAMPLE_RATE); } catch (Throwable ignored) {}
                try { br = mf.getInteger(MediaFormat.KEY_BIT_RATE); } catch (Throwable ignored) {}
                try { ch = mf.getInteger(MediaFormat.KEY_CHANNEL_COUNT); } catch (Throwable ignored) {}
                if (Build.VERSION.SDK_INT >= 24) {
                    try {
                        int enc = mf.getInteger(MediaFormat.KEY_PCM_ENCODING);
                        if (enc == AudioFormat.ENCODING_PCM_16BIT) bits = 16;
                        else if (enc == AudioFormat.ENCODING_PCM_24BIT_PACKED) bits = 24;
                        else if (enc == AudioFormat.ENCODING_PCM_32BIT) bits = 32;
                        else if (enc == AudioFormat.ENCODING_PCM_8BIT) bits = 8;
                        else if (enc == AudioFormat.ENCODING_PCM_FLOAT) bits = 32;
                    } catch (Throwable ignored) {}
                }
                // 无码率字段时用声道×采样率×位深粗估（仅用于显示档位，不冒充精确码率）
                String fmt = friendlyFormat(mime);
                int tier = classifyTier(fmt, br, bits);
                String line = buildLine(fmt, sr, br, ch, bits);
                return new AudioSpec(fmt, sr, br, ch, bits, tier, line);
            }
            return null;
        } catch (Throwable e) {
            return null;
        } finally {
            try { ex.release(); } catch (Throwable ignored) {}
        }
    }

    private static String friendlyFormat(String mime) {
        String m = mime.toLowerCase(Locale.US);
        if (m.contains("flac")) return "FLAC";
        if (m.contains("mpeg") || m.contains("mp3")) return "MP3";
        if (m.contains("mp4") || m.contains("aac")) return "AAC";
        if (m.contains("wav") || m.contains("pcm")) return "WAV";
        if (m.contains("opus")) return "Opus";
        if (m.contains("ogg") || m.contains("vorbis")) return "OGG";
        if (m.contains("wma")) return "WMA";
        if (m.contains("alac")) return "ALAC";
        if (m.contains("ac3") || m.contains("eac3")) return "Dolby";
        if (m.contains("dsd")) return "DSD";
        String tail = m.substring(m.indexOf('/') + 1).toUpperCase(Locale.US);
        return tail.length() > 6 ? tail.substring(0, 6) : tail;
    }

    private static int classifyTier(String fmt, int br, int bits) {
        if ("FLAC".equals(fmt) || "WAV".equals(fmt) || "ALAC".equals(fmt)
                || "DSD".equals(fmt) || "APE".equals(fmt)) return 2;
        if (bits >= 24) return 2;
        if (br >= 256000) return 1;   // ≥256kbps 算高清
        if (br > 0) return 0;
        return -1;
    }

    private static String buildLine(String fmt, int sr, int br, int ch, int bits) {
        StringBuilder sb = new StringBuilder(fmt);
        if (sr > 0) sb.append(" · ").append(sr >= 1000 ? (sr / 1000f) + "kHz" : sr + "Hz");
        if (bits > 0) sb.append(" · ").append(bits).append("bit");
        if (br > 0) sb.append(" · ").append(br / 1000).append("kbps");
        if (ch == 1) sb.append(" · 单声道");
        else if (ch == 2) sb.append(" · 立体声");
        else if (ch > 2) sb.append(" · ").append(ch).append("声道");
        return sb.toString();
    }
}
