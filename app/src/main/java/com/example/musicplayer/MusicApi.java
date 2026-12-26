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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** yinyueku.cn api.php：搜索 / 播放地址 / 封面 / 歌词 */
public class MusicApi {
    private static final String TAG = "MusicApi";
    private static final String API = "https://www.yinyueku.cn/api.php";
    private static final ExecutorService POOL = Executors.newFixedThreadPool(3);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    public interface ListCallback { void onResult(List<Song> songs, String error); }
    public interface StringCallback { void onResult(String value, String error); }
    public interface LyricCallback { void onResult(Lrc lrc, String error); }
    /** 流式搜索：哪个音源先回就先给一批结果，最后 onDone 汇总 */
    public interface StreamListCallback {
        void onChunk(List<Song> chunk);
        void onDone(String error);
    }

    /** 歌单：neteaseId 非空时走网易云官方榜单详情（给失效榜单补歌） */
    public static class Playlist {
        public final String id, name, source, category, neteaseId;
        public int count;   // 歌曲数提示，首次加载后校正为实际数量
        public Playlist(String id, String name, String source) {
            this(id, name, source, "", null, 0);
        }
        public Playlist(String name, String category, String neteaseId, int count) {
            this(neteaseId, name, "netease", category, neteaseId, count);
        }
        public Playlist(String id, String name, String source, String category, String neteaseId, int count) {
            this.id = id; this.name = name; this.source = source;
            this.category = category; this.neteaseId = neteaseId; this.count = count;
        }
    }

    /**
     * 内置歌单：yinyueku 失效的榜单改接网易云官方榜单（实测可用），
     * 补不回来的空歌单（流行榜/DJ舞曲榜/试音人声/中文慢摇DJ）不再展示。
     */
    private static final Playlist[] SHEETS = {
            // 官方榜单
            new Playlist("飙升榜", "官方榜单", "19723756", 100),
            new Playlist("热歌榜", "官方榜单", "3778678", 200),
            new Playlist("新歌榜", "官方榜单", "3779629", 100),
            new Playlist("原创榜", "官方榜单", "2884035", 100),
            new Playlist("7785066739", "黑胶VIP热歌榜", "netease", "官方榜单", null, 50),
            new Playlist("抖音热歌", "官方榜单", "2250011882", 81),
            // 热门场景
            new Playlist("music179300044856", "百听不厌", "my", "热门场景", null, 823),
            new Playlist("music179300153426", "车载DJ", "my", "热门场景", null, 705),
            new Playlist("music174727210412", "高效助眠", "my", "热门场景", null, 366),
            new Playlist("music174723193145", "一人一首成名曲", "my", "热门场景", null, 320),
            new Playlist("music17472336238", "K歌金曲", "my", "热门场景", null, 55),
            // 曲风主题
            new Playlist("music179300427690", "流行钢琴曲", "my", "曲风主题", null, 1000),
            new Playlist("music174727460767", "红歌经典", "my", "曲风主题", null, 709),
            new Playlist("music179300323178", "欧美流行", "my", "曲风主题", null, 245),
            new Playlist("music179300550766", "流行吉他曲", "my", "曲风主题", null, 144),
            new Playlist("music174723400571", "影视金曲", "my", "曲风主题", null, 100),
            new Playlist("music174723516789", "动漫音乐", "my", "曲风主题", null, 100)
    };

    public static List<Playlist> sheets() {
        List<Playlist> list = new ArrayList<>();
        java.util.Collections.addAll(list, SHEETS);
        return list;
    }

    /** 加载歌单：失效榜单改走网易云官方榜单，其余仍走 yinyueku */
    public static void loadSheet(final Playlist p, final ListCallback cb) {
        if (p.neteaseId != null && !p.neteaseId.isEmpty()) {
            NeteaseApi.loadPlaylist(p.neteaseId, cb);
            return;
        }
        POOL.execute(() -> {
            try {
                String body = "types=playlist&id=" + enc(p.id) + "&source=" + enc(p.source);
                String resp = post(body);
                if (resp == null) { deliverList(cb, null, "歌单加载失败"); return; }
                String trimmed = resp.trim();
                JSONArray arr = trimmed.startsWith("[") ? new JSONArray(trimmed) : new JSONArray();
                List<Song> list = parseSongs(arr);
                deliverList(cb, list, list.isEmpty() ? "这个歌单暂时没有歌曲" : null);
            } catch (Throwable e) {
                Log.e(TAG, "loadSheet failed", e);
                deliverList(cb, null, "歌单加载失败：" + e.getMessage());
            }
        });
    }

    /**
     * 搜索：主站(yinyueku) + 歌曲海 同时搜，合并去重后一起返回。
     * 这样歌曲海的周杰伦原版《晴天》不会被主站的翻唱版挡住。
     * 全失败时才回调错误。
     */
    public static void search(final String keyword, final ListCallback cb) {
        POOL.execute(() -> {
            try {
                if (keyword == null || keyword.trim().isEmpty()) {
                    deliverList(cb, null, "请输入关键词"); return;
                }
                String q = keyword.trim();
                // 1) 主站 + 2) 歌曲海：并行请求，避免慢音源串行叠加等待
                final java.util.concurrent.atomic.AtomicReference<List<Song>> mainRef =
                        new java.util.concurrent.atomic.AtomicReference<>(new ArrayList<>());
                final java.util.concurrent.atomic.AtomicReference<List<Song>> gqhRef =
                        new java.util.concurrent.atomic.AtomicReference<>();
                Thread tMain = new Thread(() -> {
                    try {
                        String body = "types=search&count=20&pages=1&name=" + enc(q);
                        String resp = post(body);
                        if (resp != null) {
                            String trimmed = resp.trim();
                            JSONArray arr = trimmed.startsWith("[")
                                    ? new JSONArray(trimmed)
                                    : new JSONObject(trimmed).optJSONArray("items");
                            if (arr != null) mainRef.set(parseSearchArray(arr));
                        }
                    } catch (Throwable ignore) {}
                }, "cv-search-main");
                Thread tGqh = new Thread(() -> {
                    try { gqhRef.set(GequhaiApi.searchSync(q)); } catch (Throwable ignore) {}
                }, "cv-search-gqh");
                tMain.start();
                tGqh.start();
                try { tMain.join(26000); } catch (InterruptedException ignore) {}
                try { tGqh.join(26000); } catch (InterruptedException ignore) {}
                List<Song> mainList = mainRef.get();
                List<Song> gqhList = gqhRef.get();

                // 3) 合并：主站在前，歌曲海在后，按歌名+歌手去重
                List<Song> merged = new ArrayList<>();
                java.util.Set<String> seen = new java.util.HashSet<>();
                for (Song s : mainList) {
                    String k = dedupKey(s);
                    if (seen.add(k)) merged.add(s);
                }
                if (gqhList != null) {
                    for (Song s : gqhList) {
                        String k = dedupKey(s);
                        if (seen.add(k)) merged.add(s);
                    }
                }
                if (merged.isEmpty()) {
                    deliverList(cb, null, "两个音源都没搜到相关歌曲"); return;
                }
                // 4) 排序：歌名/歌手与关键词更匹配的排前面（如搜"晴天 周杰伦"→周杰伦版在前）
                sortByRelevance(merged, q);
                deliverList(cb, merged, null);
            } catch (Throwable e) {
                Log.e(TAG, "search failed", e);
                deliverList(cb, null, "搜索失败：" + e.getMessage());
            }
        });
    }

    /** 流式搜索：主站与歌曲海各自返回就立即回调一批，界面可边搜边显示 */
    public static void searchStreaming(final String keyword, final StreamListCallback cb) {
        POOL.execute(() -> {
            if (keyword == null || keyword.trim().isEmpty()) {
                MAIN.post(() -> cb.onDone("请输入关键词")); return;
            }
            final String q = keyword.trim();
            final java.util.concurrent.atomic.AtomicInteger left =
                    new java.util.concurrent.atomic.AtomicInteger(2);
            final java.util.concurrent.atomic.AtomicInteger got =
                    new java.util.concurrent.atomic.AtomicInteger(0);
            java.util.concurrent.atomic.AtomicBoolean doneOnce =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            final java.util.concurrent.atomic.AtomicBoolean done = doneOnce;
            Runnable finish = () -> {
                if (left.decrementAndGet() == 0 && done.compareAndSet(false, true)) {
                    MAIN.post(() -> cb.onDone(got.get() == 0 ? "两个音源都没搜到相关歌曲" : null));
                }
            };
            Thread tMain = new Thread(() -> {
                try {
                    String body = "types=search&count=20&pages=1&name=" + enc(q);
                    String resp = post(body);
                    if (resp != null) {
                        String trimmed = resp.trim();
                        JSONArray arr = trimmed.startsWith("[")
                                ? new JSONArray(trimmed)
                                : new JSONObject(trimmed).optJSONArray("items");
                        if (arr != null) {
                            final List<Song> l = parseSearchArray(arr);
                            got.addAndGet(l.size());
                            if (!l.isEmpty()) MAIN.post(() -> cb.onChunk(l));
                        }
                    }
                } catch (Throwable ignore) {}
                finally { finish.run(); }
            }, "cv-search-stream-main");
            Thread tGqh = new Thread(() -> {
                try {
                    final List<Song> l = GequhaiApi.searchSync(q);
                    if (l != null && !l.isEmpty()) {
                        got.addAndGet(l.size());
                        MAIN.post(() -> cb.onChunk(l));
                    }
                } catch (Throwable ignore) {}
                finally { finish.run(); }
            }, "cv-search-stream-gqh");
            tMain.start();
            tGqh.start();
        });
    }

    /** 主站结果里记录 url_id → sign：网易云来源的歌缺 sign 时可直接走主站完整源，免去 15s 重搜 */
    private static final java.util.Map<String, String> MAIN_SIGN =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile android.content.SharedPreferences signPrefs = null;

    /** 启动时恢复历史 sign（持久化避免每次冷启动都要重新搜索一次主站） */
    public static void init(android.content.Context ctx) {
        if (signPrefs != null || ctx == null) return;
        try {
            android.content.SharedPreferences sp = ctx.getApplicationContext()
                    .getSharedPreferences("cv_main_sign", android.content.Context.MODE_PRIVATE);
            signPrefs = sp;
            java.util.Map<String, ?> all = sp.getAll();
            for (java.util.Map.Entry<String, ?> e : all.entrySet()) {
                Object v = e.getValue();
                if (v instanceof String && !((String) v).isEmpty()) MAIN_SIGN.put(e.getKey(), (String) v);
            }
        } catch (Throwable ignore) {}
    }

    private static void rememberSign(JSONObject o) {
        if (o == null) return;
        String sign = o.optString("sign", "");
        String uid = o.optString("url_id", "");
        String src = o.optString("source", "netease");
        if (sign.isEmpty() || uid.isEmpty()) return;
        String key = src + "|" + uid;
        if (sign.equals(MAIN_SIGN.get(key))) return;
        MAIN_SIGN.put(key, sign);
        try {
            if (signPrefs != null) signPrefs.edit().putString(key, sign).apply();
        } catch (Throwable ignore) {}
    }

    private static String cachedSign(Song s) {
        if (s == null) return null;
        String src = nullToEmpty(s.source);
        String uid = nullToEmpty(s.urlId);
        if (uid.isEmpty()) return null;
        String v = MAIN_SIGN.get(src + "|" + uid);
        if (v == null) v = MAIN_SIGN.get("netease|" + uid);
        return v;
    }

    /** 去重键：歌名+歌手（小写去空格） */
    private static String dedupKey(Song s) {
        String t = s.title == null ? "" : s.title.toLowerCase().replaceAll("\\s", "");
        String a = s.artist == null ? "" : s.artist.toLowerCase().replaceAll("\\s", "");
        return t + "|" + a;
    }

    /** 相关性排序：关键词里出现的歌手/歌名匹配度高的排前；同分保持原顺序（主站优先） */
    private static void sortByRelevance(List<Song> list, String keyword) {
        final String kw = keyword.toLowerCase().trim();
        final String[] parts = kw.split("\\s+");
        java.util.Collections.sort(list, (a, b) -> {
            int sa = relevance(a, parts), sb = relevance(b, parts);
            return Integer.compare(sb, sa); // 降序，高分在前
        });
    }

    /** 匹配分：歌名包含关键词 +2，歌手包含关键词/关键词含歌手 +3，完全相等额外 +2 */
    public static int relevance(Song s, String[] parts) {
        int score = 0;
        String t = s.title == null ? "" : s.title.toLowerCase();
        String a = s.artist == null ? "" : s.artist.toLowerCase();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (t.equals(p)) score += 4;
            else if (t.contains(p)) score += 2;
            if (a.contains(p)) score += 3;
            else if (p.contains(a) && a.length() >= 2) score += 3;
        }
        return score;
    }

    private static List<Song> parseSearchArray(JSONArray arr) {
        List<Song> list = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            rememberSign(o);
            JSONArray ar = o.optJSONArray("artist");
            String artist = (ar != null && ar.length() > 0)
                    ? joinArray(ar) : o.optString("artist", "未知歌手");
            String name = o.optString("name", "未知歌曲");
            String id = o.optString("id", "");
            list.add(Song.online(id, name, artist, o.optString("album", "未知专辑"),
                    o.optString("pic_id", ""), o.optString("url_id", id),
                    o.optString("lyric_id", id), o.optString("source", "netease"),
                    o.optString("sign", ""), o.optString("quark_ref", "")));
        }
        return list;
    }

    /** 直链短缓存：避免每次切歌都重新 POST 主站（实测解析本身 0.6~1.5s，是切歌慢的主因） */
    private static final class CachedUrl {
        final String url; final long expireAt;
        CachedUrl(String u, long e) { url = u; expireAt = e; }
    }
    private static final java.util.Map<String, CachedUrl> URL_CACHE =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, CachedUrl>(64) {
                @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, CachedUrl> e) {
                    return size() > 64;
                }
            });
    private static final long URL_TTL = 10 * 60 * 1000L; // 10 分钟，失效时播放侧清缓存重解析

    private static String urlCacheKey(Song s) {
        if (s == null) return null;
        return nullToEmpty(s.source) + "|" + nullToEmpty(s.urlId) + "|" + nullToEmpty(s.sign);
    }

    /** 播放失败时清掉该歌直链缓存，强制重新解析 */
    public static void invalidateUrl(Song s) {
        String k = urlCacheKey(s);
        if (k != null) URL_CACHE.remove(k);
    }

    /** 后台预解析下一首，只填缓存不影响当前播放 */
    public static void prefetchUrl(final Song s) {
        if (s == null || !s.online) return;
        String k = urlCacheKey(s);
        CachedUrl c = k == null ? null : URL_CACHE.get(k);
        if (c != null && System.currentTimeMillis() < c.expireAt) return;
        POOL.execute(() -> {
            try { resolveUrl(s, (url, err) -> {}); } catch (Throwable ignore) {}
        });
    }

    /** 单曲手动选音源线路（借鉴 AlgerMusicPlayer 的「音乐单独选择音源解析」） */
    public static final int ROUTE_AUTO = 0;      // 自动：官方快通道 → 主站 → 无损 → 备用
    public static final int ROUTE_OFFICIAL = 1;  // 网易云官方 320K（最快）
    public static final int ROUTE_LOSSLESS = 2;  // 网易云无损 FLAC 优先
    public static final int ROUTE_MAIN = 3;      // 聚合主站 yinyueku
    public static final int ROUTE_BACKUP = 4;    // 歌曲海备用

    public static String routeName(int route) {
        switch (route) {
            case ROUTE_OFFICIAL: return "网易云官方 320K";
            case ROUTE_LOSSLESS: return "网易云无损优先";
            case ROUTE_MAIN: return "聚合主站";
            case ROUTE_BACKUP: return "歌曲海备用";
            default: return "自动";
        }
    }

    /** 指定线路解析（只对当前这一首生效，播完自动恢复自动线路） */
    public static void resolveUrlWithRoute(final Song s, final int route, final StringCallback cb) {
        if (s == null) { deliverString(cb, null, "没有歌曲"); return; }
        if (route == ROUTE_AUTO) { resolveUrl(s, cb); return; }
        invalidateUrl(s);
        switch (route) {
            case ROUTE_OFFICIAL:
                POOL.execute(() -> {
                    String u = resolveFastNetease(s, null);
                    deliverString(cb, u, u == null ? "官方只有试听或不可用，试试其它线路" : null);
                });
                break;
            case ROUTE_LOSSLESS:
                NeteaseApi.resolveUrl(s, (url, err) -> POOL.execute(() -> {
                    if (url != null && isPreviewClip(url, s)) resolveMainFull(s, cb, url);
                    else deliverString(cb, url, err);
                }));
                break;
            case ROUTE_MAIN:
                resolveUrlInternal(s, cb, false, false);
                break;
            case ROUTE_BACKUP:
                GequhaiApi.resolveUrl(s, (url, err) -> POOL.execute(() -> {
                    if (url != null && isPreviewClip(url, s)) upgradeFromPreview(s, cb, url);
                    else deliverString(cb, url, err);
                }));
                break;
            default:
                resolveUrl(s, cb);
        }
    }

    /** 按音源分流，主站失败或给试听片段时自动换源；主站直链命中短缓存时秒回 */
    public static void resolveUrl(final Song s, final StringCallback cb) {
        resolveUrlInternal(s, cb, true, true);
    }

    /** 后台预热下一首的播放直链（不回调 UI，只填直链缓存，下一首/播完自动切歌时秒开） */
    public static void warmUrl(final Song s) {
        if (s == null || !s.online) return;
        String ck = urlCacheKey(s);
        if (ck != null) {
            CachedUrl hit = URL_CACHE.get(ck);
            if (hit != null && System.currentTimeMillis() < hit.expireAt) return;
        }
        new Thread(() -> resolveUrlInternal(s, (url, err) -> {}, true, true), "cv-warm-url").start();
    }

    /** 同一直链的并发解析请求：预取与手动切歌撞上同一首时合并成一次，避免重复慢请求 */
    private static final java.util.Map<String, java.util.List<StringCallback>> PENDING =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static void resolveUrlInternal(final Song s, final StringCallback cb,
                                           final boolean allowFast, final boolean useCache) {
        final String ck = urlCacheKey(s);
        if (useCache && ck != null) {
            CachedUrl hit = URL_CACHE.get(ck);
            if (hit != null && System.currentTimeMillis() < hit.expireAt) {
                deliverString(cb, hit.url, null);
                return;
            }
            if (hit != null) URL_CACHE.remove(ck);
            synchronized (PENDING) {
                java.util.List<StringCallback> ex = PENDING.get(ck);
                if (ex != null) { ex.add(cb); return; }
                java.util.List<StringCallback> fresh = new ArrayList<>();
                fresh.add(cb);
                PENDING.put(ck, fresh);
            }
            resolveUrlCore(s, (v, e) -> {
                java.util.List<StringCallback> list;
                synchronized (PENDING) { list = PENDING.remove(ck); }
                if (list == null) { deliverString(cb, v, e); return; }
                for (StringCallback w : list) deliverString(w, v, e);
            }, allowFast);
            return;
        }
        resolveUrlCore(s, cb, allowFast);
    }

    /** 真正的解析分流（缓存命中/并发合并已在 resolveUrlInternal 处理） */
    private static void resolveUrlCore(final Song s, final StringCallback cb, final boolean allowFast) {
        final String ck = urlCacheKey(s);
        if (isNetease(s)) {
            // 网易云未登录大量返回 30/45 秒试听（128K、481~720KB），必须过最终拦截，
            // 拿不到完整版（或只给试听）时改走主站完整源（实测主站给 8~11MB 完整版）
            NeteaseApi.resolveUrl(s, (url, err) -> POOL.execute(() -> {
                if (url == null) { resolveMainFull(s, cb, null); return; }
                if (isPreviewClip(url, s)) { resolveMainFull(s, cb, url); return; }
                if (ck != null) URL_CACHE.put(ck, new CachedUrl(url, System.currentTimeMillis() + URL_TTL));
                deliverString(cb, url, null);
            }));
            return;
        }
        if (isBackup(s)) { GequhaiApi.resolveUrl(s, (url, err) -> POOL.execute(() -> {
            if (url != null && isPreviewClip(url, s)) {
                upgradeFromPreview(s, cb, url);
            } else deliverString(cb, url, err);
        })); return; }
        POOL.execute(() -> {
            try {
                // 快速通道：网易云数字 ID 直接取官方 exhigh 320K（实测 0.1~0.2s，
                // 响应自带 size 可判试听）；主站 types=url 实测 3~4s，仅作兜底。
                if (allowFast) {
                    String fast = resolveFastNetease(s, ck);
                    if (fast != null) {
                        deliverString(cb, fast, null); return;
                    }
                }
                String body = "types=url&id=" + enc(nullToEmpty(s.urlId))
                        + "&source=" + enc(nullToEmpty(s.source))
                        + "&sign=" + enc(nullToEmpty(s.sign));
                String resp = post(body);
                String url = extractUrl(resp);
                if (url != null) {
                    boolean prev = isPreviewClip(url, s);
                    if (!prev) {
                        if (ck != null) URL_CACHE.put(ck, new CachedUrl(url, System.currentTimeMillis() + URL_TTL));
                        deliverString(cb, url, null); return;
                    }
                    // 主站只给试听片段 → 自动换网易云无损/320K 完整源
                    upgradeFromPreview(s, cb, url);
                    return;
                }
                // 主站直链失效 —— 先试无损源，再走备用音源兜底
                upgradeFromPreview(s, cb, null);
            } catch (Throwable e) {
                Log.e(TAG, "resolveUrl failed", e);
                upgradeFromPreview(s, cb, null);
            }
        });
    }

    /**
     * 试听片段检测：Range bytes=0-0 取真实总长度，明显过短（<1.2MB，约 30s@320K / 75s@128K）
     * 且歌曲本身不是短音频时判为试听/截断片段。探测失败时不误杀，按正常链接放行。
     */
    /** 探测结果短缓存：同一条直链切回来时零额外等待 */
    private static final java.util.Map<String, Boolean> PREVIEW_CACHE =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, Boolean>(128) {
                @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> e) {
                    return size() > 128;
                }
            });

    /** 试听探测专用线程池：主线程绝对不能发网络请求（见 isPreviewClip） */
    private static final java.util.concurrent.ExecutorService PROBE_POOL =
            java.util.concurrent.Executors.newCachedThreadPool();

    private static boolean isPreviewClip(final String url, Song song) {
        if (url == null || !url.startsWith("http")) return false;
        Boolean cached = PREVIEW_CACHE.get(url);
        if (cached != null) return cached;
        // NeteaseApi 的回调在主线程（MAIN.post）：若直接在回调里做 Range 请求，Android 会抛
        // NetworkOnMainThreadException，又被 catch(Throwable) 吞成 false → 30 秒试听被放行。
        // 因此主线程调用时转给后台线程探测后再取结果。
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            try {
                java.util.concurrent.Future<Boolean> f =
                        PROBE_POOL.submit(() -> probePreview(url));
                return f.get(4200, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (Throwable e) {
                return false;
            }
        }
        return probePreview(url);
    }

    /** 真正的 Range 探测：返回 true=试听/截断片段；异常时返回 false 不误杀 */
    private static boolean probePreview(String url) {
        Boolean cached = PREVIEW_CACHE.get(url);
        if (cached != null) return cached;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(2500);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
            conn.setRequestProperty("Range", "bytes=0-0");
            int code = conn.getResponseCode();
            if (code != 200 && code != 206) return false;
            long total = 0;
            String cr = conn.getHeaderField("Content-Range");
            if (cr != null) {
                int slash = cr.lastIndexOf('/');
                if (slash >= 0) {
                    try { total = Long.parseLong(cr.substring(slash + 1).trim()); } catch (Throwable ignore) {}
                }
            }
            if (total <= 0) {
                try { total = Long.parseLong(conn.getHeaderField("Content-Length")); } catch (Throwable ignore) {}
            }
            if (total <= 0) return false;
            // 不做「短时长豁免」：网易云未登录试听常被标成 dt=30s/45s，
            // 豁免会把试听直接放行。在线歌按真实大小 <1.2MB 一律判试听。
            boolean preview = total < 1_200_000L;
            PREVIEW_CACHE.put(url, preview);
            return preview;
        } catch (Throwable e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 试听片段/主站失效时升级到网易云无损源，仍失败再用歌曲海兜底 */
    /** 试听片段/主站失效时先换源；网易云若仍给试听，优先改走主站完整版 */
    private static void upgradeFromPreview(final Song s, final StringCallback cb, final String fallbackUrl) {
        final String numericId = (s != null && s.songId != null) ? s.songId : "";
        boolean canUseNetease = "netease".equalsIgnoreCase(nullToEmpty(s == null ? null : s.source))
                || numericId.matches("\\d{6,}");
        if (canUseNetease) {
            NeteaseApi.resolveUrl(s, (url, err) -> POOL.execute(() -> {
                if (url != null && !isPreviewClip(url, s)) { deliverString(cb, url, null); return; }
                resolveMainFull(s, cb, fallbackUrl);
            }));
        } else {
            resolveMainFull(s, cb, fallbackUrl);
        }
    }

    /** 试听片段兜底：强制重新解析完整版（主站/搜索完整源），忽略当前失效直链 */
    public static void resolveFullVersion(final Song s, final StringCallback cb) {
        if (s == null) { deliverString(cb, null, "没有歌曲"); return; }
        resolveMainFull(s, cb, null);
    }

    /** 主站完整源（实测同一首歌主站给 8~11MB 完整版，网易云未登录常给 30/45 秒试听） */
    private static void resolveMainFull(final Song s, final StringCallback cb, final String fallbackUrl) {
        POOL.execute(() -> {
            try {
                String sign = nullToEmpty(s.sign);
                if (sign.isEmpty()) {
                    String cached = cachedSign(s);   // 搜索时顺手登记的主站 sign，省掉一次 10s+ 的重搜
                    if (cached != null) sign = cached;
                }
                String body = "types=url&id=" + enc(nullToEmpty(s.urlId))
                        + "&source=" + enc(nullToEmpty(s.source))
                        + "&sign=" + enc(sign);
                String url = extractUrl(post(body));
                if (url != null && !isPreviewClip(url, s)) {
                    String ck = urlCacheKey(s);
                    if (ck != null) URL_CACHE.put(ck, new CachedUrl(url, System.currentTimeMillis() + URL_TTL));
                    deliverString(cb, url, null); return;
                }
                if (fallbackUrl != null && !isPreviewClip(fallbackUrl, s)) {
                    deliverString(cb, fallbackUrl, null); return;
                }
                resolveByMainSearch(s, cb);
            } catch (Throwable e) {
                if (fallbackUrl != null && !isPreviewClip(fallbackUrl, s)) deliverString(cb, fallbackUrl, null);
                else resolveByMainSearch(s, cb);
            }
        });
    }

    /** 终极兜底：按歌名搜主站拿到带 sign 的结果，再取完整版直链（网易云来源缺 sign 时特别有用） */
    private static void resolveByMainSearch(final Song s, final StringCallback cb) {
        POOL.execute(() -> {
            try {
                String q = cleanQuery(s);
                if (q == null || q.isEmpty()) {
                    deliverString(cb, null, "播放地址失效"); return;
                }
                String resp = post("types=search&count=10&pages=1&name=" + enc(q));
                if (resp != null) {
                    String trimmed = resp.trim();
                    JSONArray arr = trimmed.startsWith("[")
                            ? new JSONArray(trimmed)
                            : new JSONObject(trimmed).optJSONArray("items");
                    if (arr != null) {
                        List<Song> hits = parseSearchArray(arr);
                        Song best = pickBest(hits, s);
                        String body = "types=url&id=" + enc(nullToEmpty(best.urlId))
                                + "&source=" + enc(nullToEmpty(best.source))
                                + "&sign=" + enc(nullToEmpty(best.sign));
                        String u = extractUrl(post(body));
                        if (u != null && !isPreviewClip(u, s)) {
                            String ck = urlCacheKey(s);
                            if (ck != null) URL_CACHE.put(ck, new CachedUrl(u, System.currentTimeMillis() + URL_TTL));
                            deliverString(cb, u, null); return;
                        }
                    }
                }
                deliverString(cb, null, "该歌曲目前只有试听，暂无完整版音源");
            } catch (Throwable e) {
                deliverString(cb, null, "该歌曲目前只有试听，暂无完整版音源");
            }
        });
    }

    /** 强制走备用音源解析直链（在线歌主站直链播放失败时调用） */
    public static void resolveUrlFromBackup(final Song s, final StringCallback cb) {
        upgradeFromPreview(s, cb, null);
    }

    /** 备用音源兜底：按歌名(去括号)搜索，取第一条后解析目标字段 */
    private static void fallbackResolve(final Song s, final StringCallback cb, final int kind) {
        String q = cleanQuery(s);
        if (q == null || q.isEmpty()) {
            deliverFallback(cb, kind, "播放地址失效"); return;
        }
        GequhaiApi.search(q, (list, err) -> {
            if (list == null || list.isEmpty()) {
                if (kind == 0) resolveByMainSearch(s, cb);
                else deliverFallback(cb, kind, "播放地址失效");
                return;
            }
            Song hit = pickBest(list, s);
            if (kind == 1) GequhaiApi.resolvePic(hit, cb);
            else GequhaiApi.resolveUrl(hit, (url, e) -> POOL.execute(() -> {
                if (url != null && isPreviewClip(url, s)) resolveByMainSearch(s, cb);
                else deliverString(cb, url, e);
            }));
        });
    }

    /** 歌名去副标题括号，提升备用音源命中率 */
    private static String cleanQuery(Song s) {
        if (s == null || s.title == null) return null;
        String t = s.title.replaceAll("[（(].*?[)）]", "").trim();
        return t.isEmpty() ? s.title.trim() : t;
    }

    /** 从候选里挑歌名+歌手最接近的（歌名去括号相等且歌手匹配优先） */
    private static Song pickBest(List<Song> list, Song origin) {
        String want = cleanQuery(origin);
        String wantArtist = normalArtist(origin == null ? null : origin.artist);
        // 第一轮：歌名相等 且 歌手匹配
        if (!wantArtist.isEmpty()) {
            for (Song c : list) {
                String t = cleanTitle(c);
                if (t.equals(want) && normalArtist(c.artist).contains(wantArtist)) return c;
            }
        }
        // 第二轮：歌名相等
        for (Song c : list) {
            if (cleanTitle(c).equals(want)) return c;
        }
        return list.get(0);
    }

    private static String cleanTitle(Song c) {
        String t = c == null || c.title == null ? "" : c.title;
        return t.replaceAll("[（(].*?[)）]", "").replaceAll("\\[[^]]*\\]", "").trim();
    }

    /** 歌手名归一化：去 "G.E.M." 这类前缀点号、空格，便于包含匹配 */
    private static String normalArtist(String a) {
        if (a == null) return "";
        return a.replace(".", "").replace(" ", "").toLowerCase();
    }

    private static void deliverFallback(StringCallback cb, int kind, String err) {
        deliverString(cb, null, kind == 1 ? "无封面" : err);
    }

    private static boolean isBackup(Song s) {
        return s != null && s.provider == Song.PROVIDER_GEQUHAI;
    }

    private static boolean isNetease(Song s) {
        return s != null && s.provider == Song.PROVIDER_NETEASE;
    }

    /** 网易云无损搜索入口（GD 镜像 FLAC 优先），失败回落到普通在线搜索 */
    public static void searchNetease(final String keyword, final ListCallback cb) {
        NeteaseApi.search(keyword, (list, err) -> {
            if (list != null && !list.isEmpty()) { deliverList(cb, list, null); return; }
            // 网易云没搜到 → 回落到普通在线搜索（主站 + 歌曲海）
            search(keyword, cb);
        });
    }

    public static void resolvePic(final Song s, final StringCallback cb) {
        if (isNetease(s)) { NeteaseApi.resolvePic(s, cb); return; }
        if (isBackup(s)) { GequhaiApi.resolvePic(s, cb); return; }
        POOL.execute(() -> {
            try {
                if (s.picId == null || s.picId.isEmpty()) {
                    fallbackResolve(s, cb, 1); return;
                }
                // 关键：封面接口验签需要 song=<歌曲原始id>，缺失会返回"签名错误"。
                // 必须用 songId 字符串（腾讯/酷狗ID含字母，parseLong 后是 0 会验签失败）。
                String songId = (s.songId != null && !s.songId.isEmpty())
                        ? s.songId : String.valueOf(s.id);
                String body = "types=pic&id=" + enc(s.picId)
                        + "&source=" + enc(nullToEmpty(s.source))
                        + "&song=" + enc(songId)
                        + "&sign=" + enc(nullToEmpty(s.sign));
                String resp = post(body);
                String url = extractUrl(resp);
                if (url != null) deliverString(cb, url, null);
                else fallbackResolve(s, cb, 1);
            } catch (Throwable e) {
                fallbackResolve(s, cb, 1);
            }
        });
    }

    public static void resolveLyric(final Song s, final LyricCallback cb) {
        if (isNetease(s)) { NeteaseApi.resolveLyric(s, cb); return; }
        if (isBackup(s)) { GequhaiApi.resolveLyric(s, cb); return; }
        POOL.execute(() -> {
            try {
                String body = "types=lyric&id=" + enc(nullToEmpty(s.lyricId))
                        + "&source=" + enc(nullToEmpty(s.source))
                        + "&sign=" + enc(nullToEmpty(s.sign));
                String resp = post(body);
                if (resp == null) { fallbackLyric(s, cb); return; }
                JSONObject o = new JSONObject(resp);
                String raw = o.optString("lyric", "");
                if (raw.isEmpty() || raw.contains("签名错误")) {
                    fallbackLyric(s, cb); return;
                }
                Lrc lrc = Lrc.parse(raw);
                String tl = o.optString("tlyric", "");
                if (!tl.isEmpty() && !tl.contains("签名错误")) lrc.mergeTranslation(tl);
                deliverLyric(cb, lrc.isEmpty() ? null : lrc, null);
            } catch (Throwable e) {
                Log.e(TAG, "resolveLyric failed", e);
                fallbackLyric(s, cb);
            }
        });
    }

    /**
     * 查夸克网盘高音质分享链接（主站 /quark-music.php 的 lookup）。
     * 返回 pan.quark.cn/s/xxx 分享页地址；未收录或失效时回调 error。
     */
    public static void lookupQuark(final Song s, final StringCallback cb) {
        POOL.execute(() -> {
            try {
                if (s == null) { deliverString(cb, null, "没有歌曲"); return; }
                String name = cleanQuery(s);
                String artist = s.artist == null ? "" : s.artist.trim();
                if (name == null || name.isEmpty() || artist.isEmpty()) {
                    deliverString(cb, null, "缺少歌名或歌手，无法查询网盘"); return;
                }
                String url = "https://www.yinyueku.cn/quark-music.php?action=lookup"
                        + "&name=" + enc(name) + "&artist=" + enc(artist);
                String resp = get(url);
                if (resp == null) { deliverString(cb, null, "网盘查询失败"); return; }
                JSONObject o = new JSONObject(resp.trim());
                JSONObject song = o.optJSONObject("song");
                String share = song == null ? "" : song.optString("share_url", "");
                boolean found = o.optBoolean("found", false)
                        && "ready".equalsIgnoreCase(song == null ? "" : song.optString("status", ""));
                if (found && share.startsWith("https://pan.quark.cn/s/")) {
                    deliverString(cb, share, null);
                } else {
                    deliverString(cb, null, "夸克网盘暂时没有收录这首");
                }
            } catch (Throwable e) {
                Log.e(TAG, "lookupQuark failed", e);
                deliverString(cb, null, "网盘查询失败");
            }
        });
    }

    /** 简单的 GET 请求（夸克查询接口用） */
    private static String get(String url) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(25000);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
            conn.setRequestProperty("Referer", "https://www.yinyueku.cn/");
            conn.setRequestProperty("Accept", "application/json");
            if (conn.getResponseCode() != 200) return null;
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(); String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            return sb.toString();
        } finally { if (conn != null) conn.disconnect(); }
    }

    /** 歌词兜底：备用音源搜歌再取歌词 */
    private static void fallbackLyric(final Song s, final LyricCallback cb) {
        String q = cleanQuery(s);
        if (q == null || q.isEmpty()) { deliverLyric(cb, null, "暂无歌词"); return; }
        GequhaiApi.search(q, (list, err) -> {
            if (list == null || list.isEmpty()) { deliverLyric(cb, null, "暂无歌词"); return; }
            GequhaiApi.resolveLyric(pickBest(list, s), cb);
        });
    }

    private static List<Song> parseSongs(JSONArray arr) {
        List<Song> list = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            rememberSign(o);
            JSONArray ar = o.optJSONArray("artist");
            String artist = (ar != null && ar.length() > 0)
                    ? joinArray(ar) : o.optString("artist", "未知歌手");
            String name = o.optString("name", "未知歌曲");
            String id = o.optString("id", "");
            list.add(Song.online(id, name, artist, o.optString("album", "未知专辑"),
                    o.optString("pic_id", ""), o.optString("url_id", id),
                    o.optString("lyric_id", id), o.optString("source", "netease"),
                    o.optString("sign", ""), o.optString("quark_ref", "")));
        }
        return list;
    }

    private static String extractUrl(String resp) {
        try {
            if (resp == null) return null;
            JSONObject o = new JSONObject(resp.trim());
            String u = o.optString("url", "");
            return u.startsWith("http") ? u : null;
        } catch (Throwable e) { return null; }
    }

    private static String joinArray(JSONArray ar) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ar.length(); i++) {
            if (i > 0) sb.append(" / ");
            sb.append(ar.optString(i));
        }
        return sb.toString();
    }

    private static String nullToEmpty(String s) { return s == null ? "" : s; }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s == null ? "" : s, "UTF-8");
    }

    private static final String NETEASE_PLAYER =
            "https://music.163.com/api/song/enhance/player/url/v1";

    /** 网易云官方 exhigh 快速解析：0.1~0.2s，返回 320K 完整直链；失败/试听返回 null 让主站兜底 */
    private static String resolveFastNetease(Song s, String cacheKey) {
        String sid = nullToEmpty(s == null ? null : s.urlId);
        if (!"netease".equalsIgnoreCase(nullToEmpty(s == null ? null : s.source))
                || !sid.matches("\\d{6,}")) return null;
        try {
            String path = "?ids=%5B" + sid + "%5D&level=exhigh&encodeType=mp3";
            String body = "ids=[" + sid + "]&level=exhigh&encodeType=mp3";
            String resp = request(NETEASE_PLAYER + path, body,
                    "https://music.163.com/", "https://music.163.com/");
            if (resp == null) return null;
            JSONArray arr = new JSONObject(resp).optJSONArray("data");
            if (arr == null || arr.length() == 0) return null;
            JSONObject it = arr.optJSONObject(0);
            if (it == null) return null;
            String u = it.optString("url", "");
            long size = it.optLong("size", 0);
            // 官方响应自带真实文件大小：<1.2MB 判为试听片段，先试 meting 快捷完整源（实测 0.5s），
            // 实在拿不到再返回 null 走主站/types=url 慢路径
            if (u.startsWith("http") && size > 0 && size < 1_200_000L) {
                String full = NeteaseApi.metingFullUrl(sid);
                if (full == null) return null;
                s.qualityTag = "320K";
                if (cacheKey != null) {
                    URL_CACHE.put(cacheKey, new CachedUrl(full, System.currentTimeMillis() + URL_TTL));
                }
                return full;
            }
            if (!u.startsWith("http")) {
                String full = NeteaseApi.metingFullUrl(sid);
                if (full != null) {
                    s.qualityTag = "320K";
                    if (cacheKey != null) {
                        URL_CACHE.put(cacheKey, new CachedUrl(full, System.currentTimeMillis() + URL_TTL));
                    }
                }
                return full;
            }
            int br = it.optInt("br", 0);
            s.qualityTag = br >= 320000 ? "320K" : (br >= 192000 ? "192K" : "128K");
            if (cacheKey != null) {
                URL_CACHE.put(cacheKey, new CachedUrl(u, System.currentTimeMillis() + URL_TTL));
            }
            return u;
        } catch (Throwable e) {
            return null;
        }
    }

    /** 通用 POST（快速通道用） */
    private static String request(String urlStr, String body, String referer, String origin) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setDoOutput(true);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
            conn.setRequestProperty("Referer", referer);
            if (origin != null) conn.setRequestProperty("Origin", origin);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            OutputStream os = conn.getOutputStream();
            os.write(data); os.flush(); os.close();
            if (conn.getResponseCode() != 200) return null;
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(); String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            return sb.toString();
        } finally { if (conn != null) conn.disconnect(); }
    }

    private static String post(String body) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(API);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(25000);
            conn.setDoOutput(true);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36");
            conn.setRequestProperty("Referer", "https://www.yinyueku.cn/");
            conn.setRequestProperty("Origin", "https://www.yinyueku.cn");
            conn.setRequestProperty("X-Requested-With", "XMLHttpRequest");
            conn.setRequestProperty("Accept", "application/json, text/plain, */*");
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            OutputStream os = conn.getOutputStream();
            os.write(data); os.flush(); os.close();
            if (conn.getResponseCode() != 200) return null;
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(); String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            return sb.toString();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void deliverList(ListCallback cb, List<Song> l, String err) {
        MAIN.post(() -> { if (cb != null) cb.onResult(l, err); });
    }
    private static void deliverString(StringCallback cb, String v, String err) {
        MAIN.post(() -> { if (cb != null) cb.onResult(v, err); });
    }
    private static void deliverLyric(LyricCallback cb, Lrc l, String err) {
        MAIN.post(() -> { if (cb != null) cb.onResult(l, err); });
    }
}
