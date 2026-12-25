package com.example.musicplayer;

import org.json.JSONObject;

/** 歌曲模型：同时支持本地音乐和在线音乐 */
public class Song {
    public long id;              // 本地 MediaStore _id，在线时为 0
    public String title;         // 歌名
    public String artist;        // 歌手
    public String album;         // 专辑
    public long duration;        // 时长(ms)，在线歌未知时为 0

    // 本地字段
    public String path;          // 本地文件路径
    public long albumId;         // 本地专辑封面 id

    // 在线字段
    public boolean online;       // true=在线歌曲
    public String songId;        // 在线歌曲原始ID（可能是非数字字符串，封面接口验签要用）
    public String source;        // netease / tencent / kugou ...
    public String sign;          // 接口签名
    public String urlId;         // 取播放地址用
    public String picId;         // 取封面用
    public String lyricId;       // 取歌词用
    public String quarkRef;      // 站点附加凭据
    public int provider;         // 音源站：0=主站(yinyueku.cn)，1=备用(歌曲海)，2=网易云(无损优先)
    public String streamUrl;     // 解析出的临时播放直链
    public String picUrl;        // 解析出的封面地址
    public String cachePath;     // 在线歌下载到本地的缓存文件路径（优先于直链播放）
    public boolean usingLocalCopy; // 运行时标记：当前播放源是本地高音质文件（非低音质缓存），仅用于状态显示
    public String qualityTag;   // 运行时标记：在线解析到的实际音质（无损FLAC/320K/128K），仅用于状态显示

    public Song(long id, String title, String artist, String album,
                long duration, String path, long albumId) {
        this.id = id;
        this.title = title == null ? "" : title;
        this.artist = artist == null || artist.isEmpty() ? "未知歌手" : artist;
        this.album = album == null || album.isEmpty() ? "未知专辑" : album;
        this.duration = duration;
        this.path = path == null ? "" : path;
        this.albumId = albumId;
        this.online = false;
    }

    public static final int PROVIDER_MAIN = 0;    // yinyueku.cn
    public static final int PROVIDER_GEQUHAI = 1; // gequhai.com 备用音源
    public static final int PROVIDER_NETEASE = 2; // 网易云音乐（GD镜像无损优先）

    public static Song online(String id, String name, String artist, String album,
                              String picId, String urlId, String lyricId,
                              String source, String sign, String quarkRef) {
        return online(id, name, artist, album, picId, urlId, lyricId,
                source, sign, quarkRef, PROVIDER_MAIN);
    }

    /** 指定音源站的在线歌曲工厂 */
    public static Song online(String id, String name, String artist, String album,
                              String picId, String urlId, String lyricId,
                              String source, String sign, String quarkRef, int provider) {
        Song s = new Song(0, name, artist, album, 0, "", 0);
        s.online = true;
        s.provider = provider;
        s.songId = id == null ? "" : id;   // 保留原始ID，不能只依赖 parseLong（腾讯/酷狗ID含字母）
        s.id = parseLong(id);
        s.source = source == null || source.isEmpty() ? "netease" : source;
        s.sign = sign == null ? "" : sign;
        s.urlId = urlId == null || urlId.isEmpty() ? id : urlId;
        s.picId = picId == null ? "" : picId;
        s.lyricId = lyricId == null || lyricId.isEmpty() ? id : lyricId;
        s.quarkRef = quarkRef == null ? "" : quarkRef;
        return s;
    }

    private static long parseLong(String v) {
        try { return Long.parseLong(v); } catch (Throwable e) { return 0; }
    }

    /** 歌词缓存/匹配/最近播放的唯一键 */
    public String cacheKey() {
        String base = sanitize(artist) + "|" + sanitize(title);
        if (online) return "net|" + base;
        return base + "|" + (duration / 1000);
    }

    private static String sanitize(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("online", online);
            o.put("id", id);
            o.put("songId", songId == null ? "" : songId);
            o.put("title", title);
            o.put("artist", artist);
            o.put("album", album);
            o.put("duration", duration);
            o.put("path", path);
            o.put("albumId", albumId);
            o.put("source", source == null ? "" : source);
            o.put("sign", sign == null ? "" : sign);
            o.put("urlId", urlId == null ? "" : urlId);
            o.put("picId", picId == null ? "" : picId);
            o.put("lyricId", lyricId == null ? "" : lyricId);
            o.put("quarkRef", quarkRef == null ? "" : quarkRef);
            o.put("provider", provider);
            o.put("streamUrl", streamUrl == null ? "" : streamUrl);
            o.put("picUrl", picUrl == null ? "" : picUrl);
            o.put("cachePath", cachePath == null ? "" : cachePath);
        } catch (Throwable ignored) {}
        return o;
    }

    public static Song fromJson(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            JSONObject o = new JSONObject(json);
            boolean on = o.optBoolean("online", false);
            Song s;
            if (on) {
                s = online(o.optString("urlId"), o.optString("title"), o.optString("artist"),
                        o.optString("album"), o.optString("picId"), o.optString("urlId"),
                        o.optString("lyricId"), o.optString("source"), o.optString("sign"),
                        o.optString("quarkRef"));
            } else {
                s = new Song(o.optLong("id"), o.optString("title"), o.optString("artist"),
                        o.optString("album"), o.optLong("duration"), o.optString("path"),
                        o.optLong("albumId"));
            }
            if (on) {
                s.songId = o.optString("songId", o.optString("urlId", ""));
                s.provider = o.optInt("provider", PROVIDER_MAIN);
            }
            s.streamUrl = o.optString("streamUrl", "");
            s.picUrl = o.optString("picUrl", "");
            s.cachePath = o.optString("cachePath", "");
            return s;
        } catch (Throwable e) {
            return null;
        }
    }

    @Override public String toString() { return title + " - " + artist; }
}
