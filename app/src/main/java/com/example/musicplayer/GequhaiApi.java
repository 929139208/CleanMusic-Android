package com.example.musicplayer;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 备用音源：歌曲海 gequhai.com
 * - 搜索：POST /api/s {keyword} 触发服务端生成结果，再 GET /search?s= 解析 HTML 表格
 * - 播放直链：GET /play/{uid} 拿 play_id，再 POST /api/music {id,type,uid} 取 url
 * - 封面/歌词：直接从 /play/{uid} 页解析
 */
public class GequhaiApi {
    private static final String TAG = "GequhaiApi";
    private static final String BASE = "https://www.gequhai.com";
    private static final String UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36";
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    // 回调接口统一复用 MusicApi 的定义，保证类型一致、可互相传递

    /** 搜索结果项：只有 uid + 歌名 + 歌手，其余解析直链时再取 */
    private static class Item {
        String uid, name, artist;
        Item(String u, String n, String a) { uid = u; name = n; artist = a; }
    }

    public static void search(final String keyword, final MusicApi.ListCallback cb) {
        POOL.execute(() -> {
            try {
                List<Song> list = searchSync(keyword);
                if (list == null) { deliverList(cb, null, "备用音源请求失败"); return; }
                if (list.isEmpty()) { deliverList(cb, new ArrayList<>(), "备用音源没有找到相关歌曲"); return; }
                deliverList(cb, list, null);
            } catch (Throwable e) {
                Log.e(TAG, "search failed", e);
                deliverList(cb, null, "备用音源搜索失败：" + e.getMessage());
            }
        });
    }

    /**
     * 同步搜索，供主站合并搜索调用。返回空列表=无结果，返回 null=请求失败。
     * 必须在工作线程调用（内部有网络请求）。
     */
    public static List<Song> searchSync(String keyword) {
        if (keyword == null || keyword.trim().isEmpty()) return new ArrayList<>();
        String q = keyword.trim();
        try {
            // 1) 触发服务端生成搜索结果
            post("/api/s", "keyword=" + enc(q));
            // 2) 抓搜索页 HTML 表格
            String html = get(BASE + "/search?s=" + enc(q));
            if (html == null) return null;
            List<Item> items = parseSearch(html);
            List<Song> list = new ArrayList<>();
            for (Item it : items) {
                // urlId 存 uid，播放时据此抓 /play/{uid}
                list.add(Song.online(it.uid, it.name, it.artist, "未知专辑",
                        "", it.uid, it.uid, "gequhai", "", "",
                        Song.PROVIDER_GEQUHAI));
            }
            return list;
        } catch (Throwable e) {
            Log.e(TAG, "searchSync failed", e);
            return null;
        }
    }

    /** 播放直链：抓播放页拿 play_id，再 POST /api/music */
    public static void resolveUrl(final Song s, final MusicApi.StringCallback cb) {
        POOL.execute(() -> {
            try {
                String uid = songUid(s);
                if (uid == null) { deliverString(cb, null, "无播放标识"); return; }
                String html = get(BASE + "/play/" + uid);
                if (html == null) { deliverString(cb, null, "获取播放页失败"); return; }
                String playId = match(html, "window.play_id", "'");
                if (playId == null) playId = match(html, "window.play_id", "\"");
                if (playId == null || playId.length() < 8) {
                    deliverString(cb, null, "播放标识失效"); return;
                }
                String body = "id=" + enc(playId) + "&type=0&uid=" + enc(uid);
                String resp = post("/api/music", body);
                if (resp == null) { deliverString(cb, null, "播放地址请求失败"); return; }
                String url = parseUrlFromJson(resp);
                if (url == null) { deliverString(cb, null, "该歌曲暂无在线音源"); return; }
                deliverString(cb, url, null);
            } catch (Throwable e) {
                Log.e(TAG, "resolveUrl failed", e);
                deliverString(cb, null, "获取播放地址失败");
            }
        });
    }

    /** 封面：播放页 window.mp3_cover */
    public static void resolvePic(final Song s, final MusicApi.StringCallback cb) {
        POOL.execute(() -> {
            try {
                String uid = songUid(s);
                if (uid == null) { deliverString(cb, null, "无封面"); return; }
                // 搜索时已可能带封面（本类暂不在搜索页取），直接抓播放页
                String html = get(BASE + "/play/" + uid);
                if (html == null) { deliverString(cb, null, "无封面"); return; }
                String cover = match(html, "window.mp3_cover", "'");
                if (cover == null) cover = match(html, "window.mp3_cover", "\"");
                if (cover != null && cover.startsWith("http")) deliverString(cb, cover, null);
                else deliverString(cb, null, "无封面");
            } catch (Throwable e) {
                deliverString(cb, null, "获取封面失败");
            }
        });
    }

    /** 歌词：播放页 #content-lrc 内容，<br /> 分行，转成标准 LRC 文本 */
    public static void resolveLyric(final Song s, final MusicApi.LyricCallback cb) {
        POOL.execute(() -> {
            try {
                String uid = songUid(s);
                if (uid == null) { deliverLyric(cb, null, "暂无歌词"); return; }
                String html = get(BASE + "/play/" + uid);
                if (html == null) { deliverLyric(cb, null, "歌词请求失败"); return; }
                // 带时间轴的歌词在 content-lrc2（content-lrc 是纯文字介绍，无时间轴）
                String raw = extractDiv(html, "content-lrc2");
                if (raw == null || raw.trim().isEmpty()) raw = extractDiv(html, "content-lrc");
                if (raw == null || raw.trim().isEmpty()) {
                    deliverLyric(cb, null, "暂无歌词"); return;
                }
                String lrc = raw.replaceAll("<br\\s*/?>", "\n").replaceAll("<[^>]+>", "")
                        .replace("&nbsp;", " ").trim();
                Lrc parsed = Lrc.parse(lrc);
                deliverLyric(cb, parsed.isEmpty() ? null : parsed, null);
            } catch (Throwable e) {
                Log.e(TAG, "resolveLyric failed", e);
                deliverLyric(cb, null, "歌词解析失败");
            }
        });
    }

    /** 取歌曲 uid：优先 urlId（搜索时存的是 uid），其次 songId */
    private static String songUid(Song s) {
        if (s == null) return null;
        if (s.urlId != null && s.urlId.matches("\\d+")) return s.urlId;
        if (s.songId != null && s.songId.matches("\\d+")) return s.songId;
        return null;
    }

    private static List<Item> parseSearch(String html) {
        List<Item> list = new ArrayList<>();
        // <tr>...<a href="/play/123"...>歌名</a>...<td ...>歌手</td>
        String[] rows = html.split("<tr>");
        for (String row : rows) {
            String href = regex(row, "href=\"(/play/(\\d+))\"", 2);
            if (href == null) continue;
            int tdEnd = row.indexOf("<td", row.indexOf("/play/"));
            String name = null, artist = "";
            // 歌名在含 /play 链接的 td 里
            int linkPos = row.indexOf("/play/");
            int aStart = row.lastIndexOf("<a", linkPos);
            int aEnd = row.indexOf("</a>", linkPos);
            if (aStart >= 0 && aEnd > aStart) {
                name = stripTags(row.substring(row.indexOf('>', aStart) + 1, aEnd));
            }
            // 歌手：链接所在 td 之后的下一个 td
            if (aEnd > 0) {
                int nextTd = row.indexOf("<td", aEnd);
                if (nextTd >= 0) {
                    int gt = row.indexOf('>', nextTd);
                    int close = row.indexOf("</td>", gt);
                    if (gt > 0 && close > gt) artist = stripTags(row.substring(gt + 1, close));
                }
            }
            if (name != null && !name.trim().isEmpty())
                list.add(new Item(href, name.trim(), artist.trim().isEmpty() ? "未知歌手" : artist.trim()));
        }
        return list;
    }

    private static String extractDiv(String html, String id) {
        int p = html.indexOf("id=\"" + id + "\"");
        if (p < 0) return null;
        int gt = html.indexOf('>', p);
        if (gt < 0) return null;
        // content-lrc 一般是 <div ...>...</div>
        int close = html.indexOf("</div>", gt);
        if (close < 0) return null;
        return html.substring(gt + 1, close);
    }

    /** 取 JS 变量 window.xxx = 'value' 或 "value" */
    private static String match(String html, String var, String quote) {
        int p = html.indexOf(var);
        if (p < 0) return null;
        int eq = html.indexOf('=', p + var.length());
        if (eq < 0) return null;
        int q1 = html.indexOf(quote, eq);
        if (q1 < 0) return null;
        int q2 = html.indexOf(quote, q1 + 1);
        if (q2 < 0) return null;
        return html.substring(q1 + 1, q2);
    }

    /** 从 {...} JSON 里取 data.url */
    private static String parseUrlFromJson(String resp) {
        try {
            org.json.JSONObject o = new org.json.JSONObject(resp.trim());
            if (o.optInt("code", 0) != 200) return null;
            org.json.JSONObject d = o.optJSONObject("data");
            String u = d == null ? "" : d.optString("url", "");
            return u.startsWith("http") ? u : null;
        } catch (Throwable e) { return null; }
    }

    private static String stripTags(String s) {
        return s == null ? "" : s.replaceAll("<[^>]+>", "").replace("&nbsp;", " ")
                .replace("&amp;", "&").trim();
    }

    private static String regex(String s, String pattern, int group) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(pattern).matcher(s);
        return m.find() ? m.group(group) : null;
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s == null ? "" : s, "UTF-8");
    }

    // Cookie 池：歌曲海搜索页首次直连返回 403 + Set-Cookie，必须带着该 Cookie 重试才给结果
    // （实测不带 Cookie 永远 403，导致「歌曲海」结果恒为空）
    private static final java.util.Map<String, String> COOKIE_JAR =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static void applyCookies(HttpURLConnection conn) {
        if (COOKIE_JAR.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, String> e : COOKIE_JAR.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        conn.setRequestProperty("Cookie", sb.toString());
    }

    private static void saveCookies(HttpURLConnection conn) {
        java.util.Map<String, java.util.List<String>> h = conn.getHeaderFields();
        if (h == null) return;
        for (java.util.Map.Entry<String, java.util.List<String>> e : h.entrySet()) {
            String key = e.getKey();
            if (key == null || !key.equalsIgnoreCase("Set-Cookie") || e.getValue() == null) continue;
            for (String line : e.getValue()) {
                if (line == null) continue;
                int semi = line.indexOf(';');
                String kv = semi > 0 ? line.substring(0, semi) : line;
                int eq = kv.indexOf('=');
                if (eq > 0) COOKIE_JAR.put(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
            }
        }
    }

    private static void drain(HttpURLConnection conn) {
        try {
            java.io.InputStream es = conn.getErrorStream();
            if (es != null) {
                byte[] buf = new byte[1024];
                while (es.read(buf) > 0) { /* 丢弃 */ }
                es.close();
            }
        } catch (Throwable ignore) {}
    }

    private static String get(String url) throws Exception {
        for (int attempt = 0; attempt < 4; attempt++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(12000);
                conn.setReadTimeout(12000);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", UA);
                conn.setRequestProperty("Referer", BASE + "/");
                applyCookies(conn);
                int code = conn.getResponseCode();
                saveCookies(conn);
                if (code == 200) return read(conn);
                drain(conn);
                if (code != 403) return null;
                // 403 为 Cookie 校验：带新 Cookie 立即重试
            } finally { if (conn != null) conn.disconnect(); }
        }
        return null;
    }

    private static String post(String path, String body) throws Exception {
        for (int attempt = 0; attempt < 3; attempt++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(BASE + path).openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(15000);
                conn.setDoOutput(true);
                conn.setRequestProperty("User-Agent", UA);
                conn.setRequestProperty("Referer", BASE + "/");
                conn.setRequestProperty("Origin", BASE);
                // 站点 play.js 原生请求用的就是 X-Requested-With: http；换成 XMLHttpRequest 会被 /api/music 直接 403
                conn.setRequestProperty("X-Requested-With", "http");
                conn.setRequestProperty("X-Custom-Header", "Key");
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
                applyCookies(conn);
                byte[] data = body.getBytes(StandardCharsets.UTF_8);
                OutputStream os = conn.getOutputStream();
                os.write(data); os.flush(); os.close();
                int code = conn.getResponseCode();
                saveCookies(conn);
                if (code == 200) return read(conn);
                drain(conn);
                if (code != 403) return null;
                // 403 = 会话校验：带新 Cookie 重试
            } finally { if (conn != null) conn.disconnect(); }
        }
        return null;
    }

    private static String read(HttpURLConnection conn) throws Exception {
        BufferedReader br = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(); String line;
        while ((line = br.readLine()) != null) sb.append(line).append('\n');
        br.close();
        return sb.toString();
    }

    private static void deliverList(MusicApi.ListCallback cb, List<Song> l, String err) {
        MAIN.post(() -> { if (cb != null) cb.onResult(l, err); });
    }
    private static void deliverString(MusicApi.StringCallback cb, String v, String err) {
        MAIN.post(() -> { if (cb != null) cb.onResult(v, err); });
    }
    private static void deliverLyric(MusicApi.LyricCallback cb, Lrc l, String err) {
        MAIN.post(() -> { if (cb != null) cb.onResult(l, err); });
    }
}
