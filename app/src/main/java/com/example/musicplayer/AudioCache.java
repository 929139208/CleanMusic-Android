package com.example.musicplayer;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 在线歌曲本地缓存：把有时效的播放直链下载到 app 私有目录，供离线/快速播放 */
public final class AudioCache {
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Set<String> DOWNLOADING = new HashSet<>();

    public interface Callback {
        void onProgress(int percent);
        void onDone(String path);
        void onFail(String err);
    }

    private AudioCache() {}

    /** 缓存根目录：app 私有外部目录，不进媒体库、无需存储权限 */
    private static File dir(Context c) {
        File base = c.getExternalFilesDir("music_cache");
        if (base == null) base = new File(c.getFilesDir(), "music_cache");
        if (!base.exists()) base.mkdirs();
        // 防止 MediaStore 把缓存音频当成"本地音乐"扫描出来（重复条目）
        File nomedia = new File(base, ".nomedia");
        if (!nomedia.exists()) {
            try { nomedia.createNewFile(); } catch (Throwable ignored) {}
        }
        return base;
    }

    /** 缓存文件名：cacheKey 的 MD5 + .mp3（播放器按文件内容识别格式，扩展名不影响） */
    private static File fileFor(Context c, Song s) {
        return new File(dir(c), md5(s.cacheKey()) + ".mp3");
    }

    /** 已缓存则返回绝对路径，否则 null */
    public static String cachedPath(Context c, Song s) {
        if (s == null) return null;
        File f = fileFor(c, s);
        return f.exists() && f.length() > 0 ? f.getAbsolutePath() : null;
    }

    public static boolean isCached(Context c, Song s) { return cachedPath(c, s) != null; }

    /** 下载在线歌到本地；进度/完成/失败都在主线程回调 */
    public static void download(Context c, Song s, Callback cb) {
        final Context app = c.getApplicationContext();
        final String key = s.cacheKey();
        synchronized (DOWNLOADING) {
            if (DOWNLOADING.contains(key)) {
                if (cb != null) MAIN.post(() -> cb.onFail("这首已在下载中"));
                return;
            }
            DOWNLOADING.add(key);
        }
        // 1) 先解析有时效的播放直链（回调已在主线程）
        MusicApi.resolveUrl(s, (url, err) -> {
            if (url == null) {
                synchronized (DOWNLOADING) { DOWNLOADING.remove(key); }
                if (cb != null) MAIN.post(() -> cb.onFail(err == null ? "获取下载地址失败" : err));
                return;
            }
            // 2) 后台下载
            POOL.execute(() -> doDownload(app, s, url, key, cb));
        });
    }

    private static void doDownload(Context app, Song s, String url, String key, Callback cb) {
        File target = fileFor(app, s);
        File tmp = new File(target.getAbsolutePath() + ".tmp");
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
            conn.setRequestProperty("Referer", "https://www.yinyueku.cn/");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
            long total = conn.getContentLengthLong();
            InputStream is = conn.getInputStream();
            OutputStream os = new FileOutputStream(tmp);
            byte[] buf = new byte[8192];
            int n; long done = 0;
            while ((n = is.read(buf)) != -1) {
                os.write(buf, 0, n);
                done += n;
                if (total > 0 && cb != null) {
                    final int pct = (int) (done * 100 / total);
                    MAIN.post(() -> cb.onProgress(pct));
                }
            }
            os.flush(); os.close(); is.close();
            if (tmp.length() < 1024) throw new IOException("文件太小，可能下载失败");
            if (target.exists()) target.delete();
            if (!tmp.renameTo(target)) { copy(tmp, target); tmp.delete(); }
            final String path = target.getAbsolutePath();
            s.cachePath = path;
            if (cb != null) MAIN.post(() -> cb.onDone(path));
        } catch (Throwable e) {
            tmp.delete();
            final String msg = e.getMessage() == null ? "下载失败" : e.getMessage();
            if (cb != null) MAIN.post(() -> cb.onFail(msg));
        } finally {
            if (conn != null) conn.disconnect();
            synchronized (DOWNLOADING) { DOWNLOADING.remove(key); }
        }
    }

    /** 删除某首歌的缓存 */
    public static void remove(Context c, Song s) {
        File f = fileFor(c, s);
        if (f.exists()) f.delete();
        File tmp = new File(f.getAbsolutePath() + ".tmp");
        if (tmp.exists()) tmp.delete();
    }

    /** 已缓存总大小（字节） */
    public static long cachedSize(Context c) {
        long total = 0;
        File[] fs = dir(c).listFiles();
        if (fs != null) for (File f : fs) if (f.isFile()) total += f.length();
        return total;
    }

    private static void copy(File from, File to) throws IOException {
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) != -1) out.write(b, 0, n);
        }
    }

    private static String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] b = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x & 0xff));
            return sb.toString();
        } catch (Throwable e) {
            return Integer.toHexString(s.hashCode());
        }
    }
}
