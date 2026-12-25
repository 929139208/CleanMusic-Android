package com.example.musicplayer;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 歌词联网匹配：调用 yinyueku.cn 的 api.php
 *  - types=search  用"歌名 歌手"搜 → 拿 id/sign/source/lyric_id
 *  - types=lyric   拿 LRC 歌词 + 翻译
 *
 * 匹配策略：歌名必须一致（或强包含）才接受，宁可无歌词也不拿别的歌的歌词。
 */
public class LyricApi {
    private static final String TAG = "LyricApi";
    private static final String API = "https://www.yinyueku.cn/api.php";
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** 及格线：歌名包含(+50)-歌手不符(-10)=40，刚好通过；完全不匹配为 -1 */
    private static final int MIN_SCORE = 40;

    /** 常见中英歌手名映射（网站常返回英文名，本地是中文名） */
    private static final Map<String, String> ARTIST_ALIAS = new HashMap<>();
    static {
        String[][] pairs = {
                {"周杰伦", "jay"}, {"林俊杰", "jj"}, {"张学友", "jacky"},
                {"刘德华", "andy"}, {"陈奕迅", "eason"}, {"郭富城", "aaron"},
                {"黎明", "leon"}, {"王力宏", "wang力宏"}, {"陶喆", "davidtao"},
                {"蔡依林", "jolin"}, {"孙燕姿", "stefanie"}, {"梁静茹", "fish"},
                {"张惠妹", "amei"}, {"那英", "na ying"}, {"韩红", "han hong"},
                {"五月天", "mayday"}, {"Beyond", "beyond"}, {"张杰", "zhang jie"},
                {"李荣浩", "li ronghao"}, {"薛之谦", "joker xue"}, {"邓紫棋", "g.e.m"}
        };
        for (String[] p : pairs) {
            ARTIST_ALIAS.put(norm(p[0]), norm(p[1]));
            ARTIST_ALIAS.put(norm(p[1]), norm(p[0]));
        }
    }

    public interface Callback {
        void onResult(Lrc lrc, String matchedTitle, String matchedArtist);
    }

    static class Hit {
        String id, source, sign, lyricId, name, artist;
        int score;
    }

    /** 根据 Song 自动匹配歌词 */
    public static void match(final Song song, final Callback cb) {
        POOL.execute(() -> {
            try {
                String title = cleanTitle(song.title);
                String artist = cleanArtist(song.artist);
                // 1. 先"歌名 歌手"精确搜，无合格结果再退化为纯歌名搜
                String q1 = (artist.isEmpty() || artist.equals("未知歌手"))
                        ? title : title + " " + artist;
                Hit best = pickBest(search(q1), song);
                if (best == null && !title.equals(q1)) {
                    best = pickBest(search(title), song);
                }
                if (best == null) { deliver(cb, null, null, null); return; }

                // 2. 拿歌词
                String[] lyricPair = lyric(best);
                if (lyricPair == null || lyricPair[0] == null || lyricPair[0].isEmpty()) {
                    deliver(cb, null, null, null); return;
                }
                Lrc lrc = Lrc.parse(lyricPair[0]);
                if (lyricPair[1] != null && !lyricPair[1].isEmpty()) {
                    lrc.mergeTranslation(lyricPair[1]);
                }
                deliver(cb, lrc.isEmpty() ? null : lrc, best.name, best.artist);
            } catch (Throwable e) {
                Log.e(TAG, "match failed", e);
                deliver(cb, null, null, null);
            }
        });
    }

    /** 手动按关键词搜索并返回歌词（用于手动选歌） */
    public static void matchByQuery(final String query, final Callback cb) {
        POOL.execute(() -> {
            try {
                JSONArray items = search(query.trim());
                Hit best = pickBestByQuery(items, query);
                if (best == null) { deliver(cb, null, null, null); return; }
                String[] pair = lyric(best);
                Lrc lrc = pair != null && pair[0] != null ? Lrc.parse(pair[0]) : null;
                if (lrc != null && pair[1] != null && !pair[1].isEmpty()) lrc.mergeTranslation(pair[1]);
                deliver(cb, lrc == null || lrc.isEmpty() ? null : lrc, best.name, best.artist);
            } catch (Throwable e) {
                Log.e(TAG, "matchByQuery failed", e);
                deliver(cb, null, null, null);
            }
        });
    }

    private static void deliver(Callback cb, Lrc lrc, String t, String a) {
        MAIN.post(() -> { if (cb != null) cb.onResult(lrc, t, a); });
    }

    private static JSONArray search(String name) throws Exception {
        String body = "types=search&search_meta=1&count=10&pages=1&name="
                + URLEncoder.encode(name, "UTF-8");
        String resp = post(body);
        if (resp == null) return null;
        String trimmed = resp.trim();
        if (trimmed.startsWith("[")) return new JSONArray(trimmed);
        JSONObject obj = new JSONObject(trimmed);
        if (obj.has("items")) return obj.getJSONArray("items");
        return null;
    }

    private static String[] lyric(Hit h) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("types=lyric")
          .append("&id=").append(URLEncoder.encode(h.lyricId, "UTF-8"))
          .append("&source=").append(URLEncoder.encode(h.source == null ? "netease" : h.source, "UTF-8"))
          .append("&song=").append(URLEncoder.encode(h.id, "UTF-8"));
        if (h.sign != null && !h.sign.isEmpty()) {
            sb.append("&sign=").append(URLEncoder.encode(h.sign, "UTF-8"));
        }
        String resp = post(sb.toString());
        if (resp == null) return null;
        JSONObject obj = new JSONObject(resp);
        return new String[]{ obj.optString("lyric"), obj.optString("tlyric") };
    }

    private static Hit toHit(JSONObject o) {
        if (o == null) return null;
        Hit h = new Hit();
        h.id = o.optString("id", null);
        h.source = o.optString("source", "netease");
        h.sign = o.optString("sign", "");
        h.lyricId = o.optString("lyric_id", null);
        h.name = o.optString("name", "");
        JSONArray ar = o.optJSONArray("artist");
        h.artist = (ar != null && ar.length() > 0) ? ar.optString(0) : "";
        return h;
    }

    /**
     * 从搜索结果挑与本地歌曲最匹配的一条。
     * 关键：歌名必须匹配，否则返回 null —— 宁可无歌词，也不拿别的歌的歌词。
     */
    private static Hit pickBest(JSONArray items, Song song) {
        Hit best = null; int bestScore = MIN_SCORE - 1;
        if (items == null) return null;
        for (int i = 0; i < items.length(); i++) {
            Hit h = toHit(items.optJSONObject(i));
            if (h == null || h.lyricId == null || h.lyricId.isEmpty()) continue;
            int s = score(song.title, song.artist, h.name, h.artist);
            if (s >= MIN_SCORE && s > bestScore) { bestScore = s; best = h; }
        }
        if (best != null) best.score = bestScore;
        return best;
    }

    /** 手动模式：按输入的关键词挑歌名最贴近的一条 */
    private static Hit pickBestByQuery(JSONArray items, String query) {
        Hit best = null; int bestScore = MIN_SCORE - 1;
        if (items == null) return null;
        String q = norm(cleanTitle(query));
        for (int i = 0; i < items.length(); i++) {
            Hit h = toHit(items.optJSONObject(i));
            if (h == null || h.lyricId == null || h.lyricId.isEmpty()) continue;
            String nt = norm(cleanTitle(h.name));
            int s = -1;
            if (!nt.isEmpty() && !q.isEmpty()) {
                if (nt.equals(q)) s = 100;
                else if (similarEnough(nt, q)) s = 50;
            }
            if (s >= MIN_SCORE && s > bestScore) { bestScore = s; best = h; }
        }
        return best;
    }

    /** 打分：歌名完全一致 +100；强包含 +50；歌手匹配 +40，包含 +20，明确不同 -10 */
    private static int score(String t1, String a1, String t2, String a2) {
        String nt1 = norm(cleanTitle(t1));
        String nt2 = norm(cleanTitle(t2));
        if (nt1.isEmpty() || nt2.isEmpty()) return -1;

        int titleScore;
        if (nt1.equals(nt2)) titleScore = 100;
        else if (similarEnough(nt1, nt2)) titleScore = 50;
        else return -1; // 歌名根本不一致 → 拒绝，防止串到别的歌

        int artistScore = 0;
        String na1 = norm(cleanArtist(a1));
        String na2 = norm(cleanArtist(a2));
        if (!na1.isEmpty() && !na2.isEmpty() && !na1.equals("未知歌手") && !na2.equals("未知歌手")) {
            if (artistEquivalent(na1, na2)) artistScore = 40;
            else if (na1.contains(na2) || na2.contains(na1)) artistScore = 20;
            else artistScore = -10;
        }
        return titleScore + artistScore;
    }

    /** 包含关系且长度接近才算相似，避免"爱"匹配到"爱情转移" */
    private static boolean similarEnough(String a, String b) {
        if (!a.contains(b) && !b.contains(a)) return false;
        int min = Math.min(a.length(), b.length());
        int max = Math.max(a.length(), b.length());
        return min >= 2 && min * 10 >= max * 6; // 较短的至少占较长的 60%
    }

    /** 歌手是否等价（含中英别名映射） */
    private static boolean artistEquivalent(String a, String b) {
        if (a.equals(b)) return true;
        String am = ARTIST_ALIAS.get(a), bm = ARTIST_ALIAS.get(b);
        if (am != null && am.equals(b)) return true;
        if (bm != null && bm.equals(a)) return true;
        if (am != null && bm != null && am.equals(bm)) return true;
        return false;
    }

    /** 清洗歌名：去扩展名/序号/音质标签/括号版本/"歌手 - 歌名"前缀 */
    private static String cleanTitle(String t) {
        if (t == null) return "";
        String s = t.trim();
        s = s.replaceAll("(?i)\\.(mp3|m4a|flac|wav|ogg|aac|wma)$", "");
        s = s.replaceAll("^\\d{1,3}[\\.\\-、\\s]+", "");
        if (s.contains(" - ")) {
            String[] parts = s.split(" - ");
            s = parts[parts.length - 1].trim();
        }
        s = s.replaceAll("[\\[【][^\\]】]*[\\]】]", " ");
        s = s.replaceAll("\\([^)]*\\)", " ");
        s = s.replaceAll("（[^）]*）", " ");
        s = s.replaceAll("\\s+", " ").trim();
        return s;
    }

    /** 清洗歌手：去 feat./&、/ 等连接与合作歌手，多人只取第一个，去括号别名 */
    private static String cleanArtist(String a) {
        if (a == null) return "";
        String s = a.trim();
        s = s.replaceAll("(?i)\\s*(feat\\.?|ft\\.?|&|with)\\s+.*$", "");
        s = s.split("[/(/&、,，]")[0].trim();
        s = s.replaceAll("[（(][^）)]*[）)]", "").trim();
        s = s.replaceAll("\\s+", " ").trim();
        return s;
    }

    private static String norm(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\-_()（）\\[\\]【】.·,，、'\"!！?？:：]", "")
                .trim();
    }

    private static String post(String body) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(API);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setDoOutput(true);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
            conn.setRequestProperty("Referer", "https://www.yinyueku.cn/");
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            OutputStream os = conn.getOutputStream();
            os.write(data); os.flush(); os.close();
            int code = conn.getResponseCode();
            if (code != 200) { Log.w(TAG, "HTTP " + code); return null; }
            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(); String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            return sb.toString();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
