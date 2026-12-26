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
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 网易云音源（无损优先）。
 * 搜索用网易云官方公开搜索接口；播放直链走三级回落：
 *   1) GD 音乐台公开镜像 FLAC（无需登录，对并发敏感，需重试退避）
 *   2) 网易云官方播放地址 exhigh（未登录一般给 320K）
 *   3) 网易云官方外链 outer/url（128K，公开可访问）
 * 三级都失败时回落到备用音源（歌曲海），保证"尽力而为、拿不到退回现有源"。
 * 参考 RuiC-MusicDock 的 netease.py / mirrors.py 实现，用 Java 原生重写。
 */
public class NeteaseApi {
    private static final String TAG = "NeteaseApi";

    private static final String SEARCH_API = "https://music.163.com/api/cloudsearch/pc";
    private static final String PLAYLIST_API = "https://music.163.com/api/playlist/detail?id=%s";
    private static final String PLAYER_API = "https://music.163.com/api/song/enhance/player/url/v1";
    private static final String LYRIC_API = "https://music.163.com/api/song/lyric";
    private static final String OUTER = "https://music.163.com/song/media/outer/url?id=%s.mp3";
    private static final String METING_API = "https://api.qijieya.cn/meting/";
    private static final String GD_API = "https://music-api.gdstudio.xyz/api.php";
    private static final String GD_REFERER = "https://music.gdstudio.xyz/";

    // 镜像对并发敏感：串行化 + 短缓存 + 失败退避，避免 503
    private static final ExecutorService GD_POOL = Executors.newSingleThreadExecutor();
    /** GD 镜像不可用时自适应冷却：连续 2 次失败后 60s 内直接走官方快通道，避免每首歌白等 */
    private static volatile long gdCooldownUntil = 0;
    private static int gdFailStreak = 0;
    private static final ExecutorService POOL = Executors.newFixedThreadPool(3);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** 无损镜像缓存：songId -> {url, expireAt} */
    private static final java.util.Map<String, String[]> MIRROR_CACHE = new java.util.HashMap<>();
    private static final long MIRROR_TTL = 6 * 60 * 1000L;

    private static final String UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36";

    /** 搜索网易云，返回在线 Song 列表（provider=PROVIDER_NETEASE），封面直接带在 picUrl 里 */
    public static void search(final String keyword, final MusicApi.ListCallback cb) {
        POOL.execute(() -> {
            try {
                if (keyword == null || keyword.trim().isEmpty()) {
                    deliverList(cb, null, "请输入关键词"); return;
                }
                String body = "s=" + enc(keyword.trim()) + "&type=1&limit=30&offset=0";
                String resp = request(SEARCH_API, "POST", body, "https://music.163.com/", null);
                if (resp == null) { deliverList(cb, null, "网易云搜索失败"); return; }
                JSONObject o = new JSONObject(resp);
                JSONObject result = o.optJSONObject("result");
                JSONArray songs = result == null ? null : result.optJSONArray("songs");
                final String[] parts = keyword.trim().toLowerCase().split("\\s+");
                List<Song> list = new ArrayList<>();
                final Map<String, Integer> scoreMap = new HashMap<>();
                if (songs != null) {
                    for (int i = 0; i < songs.length(); i++) {
                        JSONObject song = songs.optJSONObject(i);
                        Song s = songFromJson(song);
                        if (s == null) continue;
                        list.add(s);
                        scoreMap.put(s.songId, originalScore(song, s.title, s.artist, parts));
                    }
                }
                // 稳定排序：原唱/正版优先，翻唱与改编下沉；同分保持网易云原顺序
                Collections.sort(list, (a, b) -> {
                    int sa = scoreMap.containsKey(a.songId) ? scoreMap.get(a.songId) : 0;
                    int sb = scoreMap.containsKey(b.songId) ? scoreMap.get(b.songId) : 0;
                    return Integer.compare(sb, sa);
                });
                deliverList(cb, list, list.isEmpty() ? "网易云没搜到相关歌曲" : null);
            } catch (Throwable e) {
                Log.e(TAG, "search failed", e);
                deliverList(cb, null, "网易云搜索失败：" + e.getMessage());
            }
        });
    }

    /** 把网易云的歌曲 JSON（搜索/歌单详情通用）转成 Song */
    private static Song songFromJson(JSONObject song) {
        if (song == null || !song.has("id")) return null;
        String sid = String.valueOf(song.optLong("id"));
        if ("0".equals(sid) || sid.isEmpty()) return null;
        // 搜索接口用 ar/al/dt，歌单详情接口用老字段 artists/album/duration
        JSONArray ar = song.optJSONArray("ar");
        if (ar == null) ar = song.optJSONArray("artists");
        StringBuilder artist = new StringBuilder();
        if (ar != null) {
            for (int j = 0; j < ar.length(); j++) {
                if (j > 0) artist.append(" / ");
                artist.append(ar.optJSONObject(j).optString("name"));
            }
        }
        JSONObject al = song.optJSONObject("al");
        if (al == null) al = song.optJSONObject("album");
        String album = al == null ? "" : al.optString("name");
        String cover = al == null ? "" : al.optString("picUrl");
        if (cover != null && !cover.isEmpty() && !cover.contains("?")) {
            cover += "?param=300y300";
        }
        String title = song.optString("name");
        String artistStr = artist.length() == 0 ? "未知歌手" : artist.toString();
        Song s = Song.online(sid, title, artistStr,
                album.isEmpty() ? "网易云音乐" : album,
                sid, sid, sid, "netease", "", "", Song.PROVIDER_NETEASE);
        s.duration = song.optLong("dt", song.optLong("duration", 0)); // 毫秒，与 Song.duration 统一
        if (cover != null && !cover.isEmpty()) s.picUrl = cover;
        return s;
    }

    /** 加载网易云官方榜单/歌单详情，给 yinyueku 失效榜单补歌 */
    public static void loadPlaylist(final String listId, final MusicApi.ListCallback cb) {
        POOL.execute(() -> {
            try {
                String resp = request(String.format(PLAYLIST_API, listId), "GET", null,
                        "https://music.163.com/", null);
                if (resp == null) { deliverList(cb, null, "歌单加载失败"); return; }
                JSONObject o = new JSONObject(resp);
                JSONObject result = o.optJSONObject("result");
                JSONArray tracks = result == null ? null : result.optJSONArray("tracks");
                List<Song> list = new ArrayList<>();
                if (tracks != null) {
                    for (int i = 0; i < tracks.length(); i++) {
                        Song s = songFromJson(tracks.optJSONObject(i));
                        if (s != null) list.add(s);
                    }
                }
                deliverList(cb, list, list.isEmpty() ? "这个歌单暂时没有歌曲" : null);
            } catch (Throwable e) {
                Log.e(TAG, "loadPlaylist failed", e);
                deliverList(cb, null, "歌单加载失败：" + e.getMessage());
            }
        });
    }

    /** 标题里出现这些词基本都是翻唱/改编，不是原唱版本 */
    private static final Pattern COVER_MARK = Pattern.compile(
            "翻唱|cover|\\blive\\b|现场|dj|remix|伴奏|纯音乐|钢琴|吉他|弦乐|女声|男声|童声|合唱|史诗|史詩|治愈|改编|串烧|片段|剪辑|[（(\\[【]\\s*原唱|^原唱\\s*[:：]",
            Pattern.CASE_INSENSITIVE);

    /**
     * 原唱优先打分（借鉴"搜在线"的相关性排序，并利用网易云原生的翻唱元数据）：
     * - originCoverType=1 是原唱标记，2/3 是翻唱/改编
     * - originSongSimpleData 存在即明确翻唱，里面还带原唱姓名
     * - 标题里的"原唱 周杰伦"是翻唱者蹭热度的标签，必须当翻唱降权
     * - 歌手精确命中搜索关键词（如"晴天 周杰伦"）给最高权重
     */
    private static int originalScore(JSONObject song, String title, String artist, String[] parts) {
        int score = 0;
        String t = title == null ? "" : title.toLowerCase();
        String a = artist == null ? "" : artist.toLowerCase();
        for (String p : parts) {
            if (p.length() < 2) continue;
            if (t.equals(p)) score += 6;
            else if (t.contains(p)) score += 3;
            if (a.equals(p)) score += 10;
            else if (a.contains(p) || p.contains(a)) score += 4;
        }
        int oct = song.optInt("originCoverType", 0);
        JSONObject origin = song.optJSONObject("originSongSimpleData");
        String originArtist = "";
        if (origin != null) {
            JSONArray oa = origin.optJSONArray("artists");
            if (oa != null && oa.length() > 0) {
                originArtist = oa.optJSONObject(0).optString("name", "").toLowerCase();
            }
        }
        if (oct == 1) score += 10;
        else if (oct == 0) score += 3;
        else if (oct == 2) score -= 12;
        else if (oct >= 3) score -= 14;

        if (origin != null) {
            score -= 8;
            for (String p : parts) {
                if (p.length() >= 2 && !originArtist.isEmpty()
                        && (originArtist.contains(p) || p.contains(originArtist))) score += 4;
            }
        }
        if (COVER_MARK.matcher(t).find()) score -= 10;
        if (!t.contains("(") && !t.contains("（") && !t.contains("[") && !t.contains("【")) score += 2;
        if (song.has("hr")) score += 2;
        if (song.has("sq")) score += 1;
        return score;
    }

    /**
     * 解析播放直链（快失败版）：官方 320K → GD 无损 → 海棠/bugpk/官方无损（按真实大小过滤试听）。
     * 网易云只给试听或全失败时立刻回调 null，交给上层改走主站完整源，不再逐条线路白等。
     */
    public static void resolveUrl(final Song s, final MusicApi.StringCallback cb) {
        POOL.execute(() -> {
            try {
                String sid = songId(s);
                if (sid.isEmpty()) { deliverString(cb, null, "缺少歌曲 ID"); return; }

                // 1) 官方播放地址 exhigh（实测 0.15s，响应自带 size 可判试听）
                String body = "ids=[" + sid + "]&level=exhigh&encodeType=mp3";
                String resp = request(PLAYER_API + "?ids=%5B" + sid + "%5D&level=exhigh&encodeType=mp3",
                        "POST", body, "https://music.163.com/", null);
                boolean trial = false;
                if (resp != null) {
                    JSONObject o = new JSONObject(resp);
                    JSONArray data = o.optJSONArray("data");
                    if (data != null && data.length() > 0) {
                        JSONObject d0 = data.optJSONObject(0);
                        String url = d0 == null ? "" : d0.optString("url", "");
                        long size = d0 == null ? 0 : d0.optLong("size", 0);
                        if (url.startsWith("http") && !(size > 0 && size < 1_200_000L)) {
                            int br = d0.optInt("br", 0);
                            s.qualityTag = br >= 320000 ? "320K" : (br >= 192000 ? "192K" : "128K");
                            deliverString(cb, url, null); return;
                        }
                        if (url.startsWith("http") && size < 1_200_000L) trial = true;
                    }
                }
                // 官方明确只给试听：说明是 VIP 版权歌，先试 meting 快捷完整源（实测 0.5s 返回完整 MP3），
                // 拿不到再交给上层主站完整源
                if (trial) {
                    String full = metingFullUrl(sid);
                    if (full != null) { s.qualityTag = "320K"; deliverString(cb, full, null); return; }
                    deliverString(cb, null, "网易云仅提供试听");
                    return;
                }
                // 官方没给出地址（风控/地区）：同样先试 meting 快捷完整源
                {
                    String full = metingFullUrl(sid);
                    if (full != null) { s.qualityTag = "320K"; deliverString(cb, full, null); return; }
                }

                // 2) GD 音乐台 FLAC（串行执行，避免并发触发 503；连续失败自动冷却）
                final String[] holder = new String[1];
                boolean tryGd = System.currentTimeMillis() >= gdCooldownUntil;
                if (tryGd) {
                    try {
                        GD_POOL.submit(() -> holder[0] = gdMirrorFlac(sid)).get(900, TimeUnit.MILLISECONDS);
                    } catch (Throwable ignored) {}
                    if (holder[0] != null && holder[0].startsWith("http")) {
                        gdFailStreak = 0;
                        s.qualityTag = verifyQuality(holder[0], "无损FLAC", sid);
                        deliverString(cb, holder[0], null); return;
                    }
                    if (++gdFailStreak >= 2) {
                        gdCooldownUntil = System.currentTimeMillis() + 60_000L;
                        gdFailStreak = 0;
                    }
                }

                // 3) 海棠 / bugpk / 官方无损：按响应里声明的文件大小先过滤试听，全部不成直接失败
                int[] routes = {0, 1, 2};
                for (int route : routes) {
                    RouteHit hit = mirrorRoute(sid, route);
                    if (hit == null || hit.url == null || !hit.url.startsWith("http")) continue;
                    if (hit.sizeMb > 0 && hit.sizeMb * 1024 * 1024 < 2_400_000L) continue;  // 试听/截断
                    if (hit.sizeMb < 0 && looksPreviewByRange(hit.url)) continue;           // 大小未知时探一次
                    s.qualityTag = verifyQuality(hit.url, hit.tag, sid);
                    deliverString(cb, hit.url, null); return;
                }

                // 4) 都没拿到完整版：交给上层（MusicApi.resolveMainFull → 主站完整源）
                deliverString(cb, null, "网易云未给出完整音源");
            } catch (Throwable e) {
                Log.e(TAG, "resolveUrl failed", e);
                deliverString(cb, null, "网易云解析失败");
            }
        });
    }

    /** 线路返回：url + 声称档位 + 声明文件大小（MB，未知为 -1） */
    private static final class RouteHit {
        final String url, tag;
        final double sizeMb;
        RouteHit(String url, String tag, double sizeMb) {
            this.url = url; this.tag = tag; this.sizeMb = sizeMb;
        }
    }

    /** 解析 "0.46 MB" / "8.2MB" / "0B" / "812KB" 之类的大小字符串为 MB，失败返回 -1 */
    private static double parseSizeMb(String s) {
        if (s == null) return -1;
        String t = s.trim().toUpperCase();
        java.util.regex.Matcher m = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)\\s*(TB|GB|MB|KB|B)").matcher(t);
        if (!m.find()) return -1;
        try {
            double v = Double.parseDouble(m.group(1));
            switch (m.group(2)) {
                case "TB": return v * 1024 * 1024;
                case "GB": return v * 1024;
                case "MB": return v;
                case "KB": return v / 1024.0;
                default: return v / (1024.0 * 1024.0);
            }
        } catch (Throwable e) { return -1; }
    }

    /** 线路没声明大小时，用 Range bytes=0-0 读真实总长判断是否试听（<1.2MB） */
    private static boolean looksPreviewByRange(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(2500);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", UA);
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
            return total > 0 && total < 1_200_000L;
        } catch (Throwable e) {
            return false;
        } finally { if (conn != null) conn.disconnect(); }
    }

    /** 封面：搜索结果已带 picUrl，直接返回；否则回调 null 让上层走默认图 */
    public static void resolvePic(final Song s, final MusicApi.StringCallback cb) {
        if (s != null && s.picUrl != null && s.picUrl.startsWith("http")) {
            deliverString(cb, s.picUrl, null);
        } else {
            deliverString(cb, null, "无封面");
        }
    }

    /** 歌词：网易云官方歌词接口（带时间轴 + 翻译） */
    public static void resolveLyric(final Song s, final MusicApi.LyricCallback cb) {
        POOL.execute(() -> {
            try {
                String sid = songId(s);
                if (sid.isEmpty()) { deliverLyric(cb, null, "暂无歌词"); return; }
                String url = LYRIC_API + "?id=" + sid + "&lv=1&kv=1&tv=-1";
                String resp = request(url, "GET", null, "https://music.163.com/", null);
                if (resp == null) { deliverLyric(cb, null, "暂无歌词"); return; }
                JSONObject o = new JSONObject(resp);
                JSONObject lrcObj = o.optJSONObject("lrc");
                String raw = lrcObj == null ? "" : lrcObj.optString("lyric", "");
                if (raw.isEmpty()) { deliverLyric(cb, null, "暂无歌词"); return; }
                raw = raw.replace("\r", "");
                Lrc lrc = Lrc.parse(raw);
                JSONObject tlObj = o.optJSONObject("tlyric");
                String tl = tlObj == null ? "" : tlObj.optString("lyric", "");
                if (!tl.isEmpty()) lrc.mergeTranslation(tl.replace("\r", ""));
                deliverLyric(cb, lrc.isEmpty() ? null : lrc, null);
            } catch (Throwable e) {
                Log.e(TAG, "resolveLyric failed", e);
                deliverLyric(cb, null, "暂无歌词");
            }
        });
    }

    /** GD 音乐台镜像取 FLAC：带缓存 + 重试退避，失败返回 null */
    private static String gdMirrorFlac(String sid) {
        String[] hit = MIRROR_CACHE.get(sid);
        if (hit != null && hit.length >= 2) {
            long expire;
            try { expire = Long.parseLong(hit[1]); } catch (Throwable e) { expire = 0L; }
            if (System.currentTimeMillis() < expire) return hit[0];
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                String url = GD_API + "?types=url&source=netease&id=" + sid + "&br=999";
                String resp = request(url, "GET", null, GD_REFERER, "https://music.gdstudio.xyz");
                if (resp == null) { backoff(attempt); continue; }
                // 503 页面是 HTML，JSON 解析会失败 → 退避重试
                JSONObject o = new JSONObject(resp);
                String u = o.optString("url", "");
                if (!u.startsWith("http")) { backoff(attempt); continue; }
                int br = (int) Double.parseDouble(o.optString("br", "0"));
                String ext = (u.toLowerCase().contains("flac") || br >= 900) ? "flac" : "mp3";
                // 只缓存真的是无损/高码率的链接
                if ("flac".equals(ext)) {
                    MIRROR_CACHE.put(sid, new String[]{u,
                            String.valueOf(System.currentTimeMillis() + MIRROR_TTL)});
                }
                return u;
            } catch (Throwable e) {
                backoff(attempt);
            }
        }
        return null;
    }

    /**
     * 备用线路（借鉴 musicdl 的多线路思路）：每条线路都可能随时失效，逐个尝试。
     * 返回 url + 线路声称的档位 + 响应里声明的文件大小（MB，未知为 -1，用于先过滤试听片段）。
     */
    private static RouteHit mirrorRoute(String sid, int route) {
        try {
            String resp = null;
            if (route == 0) {
                // 海棠 API：?id=&level=lossless&type=json（size 形如 "0.46 MB" / "31.2 MB"）
                resp = request("https://musicapi.haitangw.net/music/wy.php?id=" + sid
                        + "&level=lossless&type=json", "GET", null, "https://music.163.com/", null);
                if (resp != null) {
                    JSONObject o = new JSONObject(resp);
                    JSONObject d = o.optJSONObject("data");
                    if (d != null) {
                        String u = d.optString("url", "");
                        String q = d.optString("quality", "");
                        if (u.startsWith("http")) return new RouteHit(u, q, parseSizeMb(d.optString("size", "")));
                    }
                }
            } else if (route == 1) {
                // bugpk：ids=&level=lossless&type=json（size 形如 "8.22MB" / "0B"）
                resp = request("https://api.bugpk.com/api/163_music?ids=" + sid
                        + "&level=lossless&type=json", "GET", null, "https://music.163.com/", null);
                if (resp != null) {
                    JSONObject o = new JSONObject(resp);
                    String u = o.optString("url", "");
                    String lv = o.optString("level", "");
                    if (u.startsWith("http")) return new RouteHit(u, lv, parseSizeMb(o.optString("size", "")));
                }
            } else if (route == 2) {
                // 官方 eapi hi-res（未登录可能只给 320K，响应带 size 字节数）
                String body = "ids=[" + sid + "]&level=lossless&encodeType=flac";
                resp = request("https://music.163.com/api/song/enhance/player/url/v1?ids=%5B"
                        + sid + "%5D&level=lossless&encodeType=flac", "POST", body,
                        "https://music.163.com/", null);
                if (resp != null) {
                    JSONArray data = new JSONObject(resp).optJSONArray("data");
                    if (data != null && data.length() > 0) {
                        JSONObject d = data.optJSONObject(0);
                        String u = d != null ? d.optString("url", "") : "";
                        if (u.startsWith("http")) {
                            int br = d.optInt("br", 0);
                            long size = d.optLong("size", 0);
                            double mb = size > 0 ? size / (1024.0 * 1024.0) : -1;
                            return new RouteHit(u, br >= 900000 ? "无损FLAC" : "高码率", mb);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * 音质真实性校验（借鉴 musicdl 的字节率判定）：
     * 声称 FLAC 但 URL 是 .mp3、或实测码率不到 320kbps 的，一律降级标为真实档位，
     * 防止"标无损实际 128K"虚标。返回真实档位标签。
     */
    private static String verifyQuality(String url, String claimed, String sid) {
        String lower = url.toLowerCase();
        boolean urlFlac = lower.contains(".flac") || lower.contains("flac");
        boolean claimLossless = claimed != null && (claimed.contains("FLAC") || claimed.contains("无损")
                || claimed.contains("hires") || claimed.contains("lossless"));
        // 声称无损但链接是 mp3 → 判定不可信
        if (claimLossless && !urlFlac) {
            long size = contentLength(url);
            long durMs = durationMs(sid);
            if (size > 0 && durMs > 0) {
                long kbps = size * 8 / (durMs / 1000) / 1000;
                if (kbps >= 900) return "无损FLAC";
                if (kbps >= 320) return "320K";
                if (kbps >= 192) return "192K";
                return "128K";
            }
            return "在线";
        }
        if (claimLossless && urlFlac) return "无损FLAC";
        if (claimed != null && claimed.contains("320")) return "320K";
        if (claimed != null && claimed.contains("192")) return "192K";
        if (claimed != null && claimed.contains("128")) return "128K";
        return "在线";
    }

    /** 用 HEAD 取 Content-Length，失败返回 0 */
    private static long contentLength(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("HEAD");
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Referer", "https://music.163.com/");
            return conn.getContentLengthLong();
        } catch (Throwable e) { return 0; }
        finally { if (conn != null) conn.disconnect(); }
    }

    /** 从搜索结果缓存或官方接口取歌曲时长(ms)，失败返回 0 */
    private static long durationMs(String sid) {
        try {
            String resp = request("https://music.163.com/api/song/detail?ids=%5B" + sid
                    + "%5D", "GET", null, "https://music.163.com/", null);
            if (resp != null) {
                JSONArray songs = new JSONObject(resp).optJSONArray("songs");
                if (songs != null && songs.length() > 0)
                    return songs.optJSONObject(0).optLong("dt", 0);
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    /**
     * 快捷完整源：meting 接口（api.qijieya.cn）302 跳转到网易云完整音频。
     * 用 Range bytes=0-0 读真实总长（不走整首下载），>=1.2MB 且不是 html 才算拿到完整版；
     * 实测 VIP 歌 0.4~1.2s 返回 7~24MB 完整 MP3。拿不到返回 null（由调用方兜底）。
     */
    public static String metingFullUrl(String sid) {
        if (sid == null || sid.isEmpty()) return null;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(METING_API + "?type=url&id=" + sid).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(5000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Range", "bytes=0-0");
            int code = conn.getResponseCode();
            if (code != 200 && code != 206) return null;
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
            if (total < 1_200_000L) return null;
            String ct = conn.getHeaderField("Content-Type");
            if (ct != null && ct.toLowerCase().contains("text/html")) return null;
            URL fin = conn.getURL();
            String u = fin == null ? null : fin.toString();
            if (u == null || !u.startsWith("http") || u.contains("api.qijieya.cn")) return null;
            return u;
        } catch (Throwable e) {
            return null;
        } finally { if (conn != null) conn.disconnect(); }
    }

    private static void backoff(int attempt) {
        try { Thread.sleep(attempt == 0 ? 1200L : 2200L); } catch (InterruptedException ignored) {}
    }

    private static String songId(Song s) {
        if (s == null) return "";
        if (s.songId != null && !s.songId.isEmpty()) return s.songId;
        if (s.id > 0) return String.valueOf(s.id);
        return "";
    }

    /** 通用 HTTP 请求。body 为 null 时 GET，否则 POST（表单）。extraAccept 可追加自定义头。 */
    private static String request(String url, String method, String body,
                                  String referer, String origin) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(12000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", UA);
            if (referer != null) conn.setRequestProperty("Referer", referer);
            if (origin != null) conn.setRequestProperty("Origin", origin);
            conn.setRequestProperty("Accept", "application/json, text/plain, */*");
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
                byte[] data = body.getBytes(StandardCharsets.UTF_8);
                OutputStream os = conn.getOutputStream();
                os.write(data); os.flush(); os.close();
            }
            int code = conn.getResponseCode();
            if (code != 200) return null;
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(); String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            return sb.toString();
        } finally { if (conn != null) conn.disconnect(); }
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s == null ? "" : s, "UTF-8");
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
