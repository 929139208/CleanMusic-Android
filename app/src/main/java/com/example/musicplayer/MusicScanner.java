package com.example.musicplayer;

import android.content.Context;
import android.database.Cursor;
import android.os.Build;
import android.provider.MediaStore;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 扫描手机本地音乐（MediaStore） */
public class MusicScanner {

    public interface Callback {
        void onScanned(List<Song> songs);
    }

    public static List<Song> scan(Context ctx) {
        List<Song> list = new ArrayList<>();
        Map<String, Long> sizeByPath = new LinkedHashMap<>();
        String[] projection = new String[]{
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ALBUM,
                MediaStore.Audio.Media.DURATION,
                MediaStore.Audio.Media.DATA,
                MediaStore.Audio.Media.ALBUM_ID,
                MediaStore.Audio.Media.SIZE
        };
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection = Arrays.copyOf(projection, projection.length + 1);
            projection[projection.length - 1] = MediaStore.Audio.Media.RELATIVE_PATH;
        }
        String selection = MediaStore.Audio.Media.IS_MUSIC + "=1 AND "
                + MediaStore.Audio.Media.DURATION + ">=10000"; // 过滤 <10秒 的片段/铃声
        String sort = MediaStore.Audio.Media.TITLE + " COLLATE NOCASE ASC";
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    projection, selection, null, sort);
            if (c != null) {
                int iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID);
                int iTitle = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE);
                int iArtist = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST);
                int iAlbum = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM);
                int iDur = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION);
                int iData = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA);
                int iAlbumId = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID);
                int iSize = c.getColumnIndex(MediaStore.Audio.Media.SIZE);
                int iRel = c.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH);
                while (c.moveToNext()) {
                    String data = c.getString(iData);
                    String rel = iRel >= 0 ? c.getString(iRel) : "";
                    if (isRecordingPath(rel, data)) continue;
                    Song s = new Song(
                            c.getLong(iId),
                            c.getString(iTitle),
                            c.getString(iArtist),
                            c.getString(iAlbum),
                            c.getLong(iDur),
                            data,
                            c.getLong(iAlbumId)
                    );
                    list.add(s);
                    sizeByPath.put(data, iSize >= 0 ? c.getLong(iSize) : 0L);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        // 文件名优先：用规范的文件名修正被内嵌标签污染的歌名/歌手
        Set<String> knownArtists = collectKnownArtists(list);
        for (Song s : list) applyFileNameFirst(s, knownArtists);
        // 同一首歌的不同格式只保留音质最高的一个
        return dedupeByQuality(list, sizeByPath);
    }

    /**
     * 文件名优先修正：从“歌手 - 歌名.ext”或“歌名 - 歌手.ext”里解析出正确的歌名/歌手。
     * 方向判断：用媒体库标签 + 全库的歌手名集合比对，哪边更像歌手就放哪边。
     */
    private static void applyFileNameFirst(Song s, Set<String> knownArtists) {
        String base = fileNameBase(s.path);
        if (base.isEmpty()) return;
        // 去掉音轨号前缀（09 xxx）和常见论坛后缀
        base = base.replaceAll("^\\d{1,3}[\\s._-]+", "").trim();
        base = base.replaceAll("(?i)[-_\\s]*(磨坊高品质音乐论坛|MOOFEEL\\.?COM)[-_\\s]*$", "").trim();
        int dash = indexOfSeparator(base);
        if (dash <= 0 || dash >= base.length() - 1) return;
        String left = base.substring(0, dash).trim();
        String right = base.substring(dash + 1).trim();
        if (left.isEmpty() || right.isEmpty()) return;

        String tagTitle = s.title == null ? "" : s.title.trim();
        String tagArtist = (s.artist == null || s.artist.equals("未知歌手")
                || s.artist.toLowerCase(Locale.ROOT).contains("unknown")) ? "" : s.artist.trim();
        // 清理脏专辑名（论坛/网站水印），避免显示“孙楠 · 磨坊高品质音乐论坛-MOOFEEL.COM”
        if (s.album != null && isJunkAlbum(s.album)) s.album = "";
        int scoreLeftArtist = artistLikelihood(left, tagArtist, knownArtists)
                + titleLikelihood(right, tagTitle);
        int scoreRightArtist = artistLikelihood(right, tagArtist, knownArtists)
                + titleLikelihood(left, tagTitle);
        if (scoreLeftArtist >= scoreRightArtist) {
            s.artist = left;
            s.title = right;
        } else {
            s.artist = right;
            s.title = left;
        }
    }

    /** 找文件名里的分隔符：“ - ”、“_”、全角短横等，只取第一个 */
    private static int indexOfSeparator(String s) {
        int best = -1;
        String[] seps = {" - ", " – ", " — ", " -", "- ", " _ ", "_", " － ", "－"};
        for (String sep : seps) {
            int i = s.indexOf(sep);
            if (i > 0 && (best < 0 || i < best)) best = i;
        }
        // 精确匹配 " - " 时位置要落在分隔符本身
        if (best >= 0) {
            char c = s.charAt(best);
            if (c == ' ' && best + 1 < s.length()) return best + 1;
        }
        return best;
    }

    /** 像歌手的程度：与标签歌手一致 +3、包含 +2、在已知歌手集合 +3 */
    private static int artistLikelihood(String part, String tagArtist, Set<String> known) {
        String p = normName(part);
        if (p.isEmpty()) return 0;
        int score = 0;
        String ta = normName(tagArtist);
        if (!ta.isEmpty()) {
            if (p.equals(ta)) score += 3;
            else if (p.contains(ta) || ta.contains(p)) score += 2;
        }
        for (String k : known) {
            if (k.equals(p)) { score += 3; break; }
            if (k.length() >= 2 && p.contains(k)) { score += 2; break; }
        }
        return score;
    }

    /** 像歌名的程度：与标签歌名一致 +3、强包含 +2 */
    private static int titleLikelihood(String part, String tagTitle) {
        String p = normName(part);
        String t = normName(tagTitle);
        if (p.isEmpty() || t.isEmpty()) return 0;
        if (p.equals(t)) return 3;
        if (p.contains(t) || t.contains(p)) {
            int min = Math.min(p.length(), t.length()), max = Math.max(p.length(), t.length());
            if (min >= 2 && min * 10 >= max * 5) return 2;
        }
        return 0;
    }

    /** 全库已知歌手名（排除 unknown / 过长 / 带分隔符的脏标签） */
    private static Set<String> collectKnownArtists(List<Song> list) {
        Set<String> set = new HashSet<>();
        for (Song s : list) {
            String raw = s.artist == null ? "" : s.artist.trim();
            if (raw.isEmpty() || raw.equals("未知歌手") || raw.toLowerCase(Locale.ROOT).contains("unknown")) continue;
            String a = normName(raw);
            if (a.isEmpty() || a.length() > 20) continue;
            if (a.contains("-") || a.contains("_") || a.contains("com")) continue;
            set.add(a);
        }
        return set;
    }

    /** 论坛/网站水印类脏专辑名 */
    private static boolean isJunkAlbum(String album) {
        String a = album.toLowerCase(Locale.ROOT);
        String[] junk = {"音乐论坛", "moofeel", "论坛", "www.", ".com", ".cn", "高品质音乐", "无损音乐", "试听", "下载", "http"};
        for (String j : junk) if (a.contains(j)) return true;
        return false;
    }

    private static String normName(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\-_()（）\\[\\]【】.·,，、'\"!！?？:：]", "")
                .trim();
    }

    /** 文件名（不含路径和扩展名） */
    private static String fileNameBase(String path) {
        if (path == null) return "";
        String name = path;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) name = name.substring(slash + 1);
        int dot = name.lastIndexOf('.');
        if (dot > 0) name = name.substring(0, dot);
        return name.trim();
    }

    /**
     * 去重：以“去掉扩展名后的文件名”归一化作为 key（只合并几乎同名的文件），
     * 版本变体（DJ/Remix/伴奏/国语/纯享/Live 等）文件名不同，会各自保留。
     * 每组内按音质优先级选择，优先级相同再比文件大小、时长。
     */
    private static List<Song> dedupeByQuality(List<Song> input, Map<String, Long> sizeByPath) {
        LinkedHashMap<String, Song> best = new LinkedHashMap<>();
        for (Song s : input) {
            String key = normalizeKey(s.title) + "|" + normalizeKey(s.artist);
            // 歌名/歌手都为空时退回文件名，避免全部合并到一起
            if (key.trim().equals("|")) key = "file:" + fileNameKey(s.path);
            Song old = best.get(key);
            if (old == null || betterQuality(s, old, sizeByPath)) {
                best.put(key, s); // LinkedHashMap 更新已有 key 不改变顺序
            }
        }
        return new ArrayList<>(best.values());
    }

    private static boolean betterQuality(Song a, Song b, Map<String, Long> sizes) {
        int qa = qualityRank(a.path), qb = qualityRank(b.path);
        if (qa != qb) return qa > qb;
        long sa = sizes.containsKey(a.path) ? sizes.get(a.path) : 0L;
        long sb = sizes.containsKey(b.path) ? sizes.get(b.path) : 0L;
        if (sa != sb) return sa > sb;
        return a.duration > b.duration;
    }

    /** 归一化文本：统一全角标点/大小写/空白 */
    private static String normalizeKey(String text) {
        if (text == null) return "";
        return text.toLowerCase(Locale.ROOT)
                .replace('，', ',')   // 中文逗号 -> 英文逗号
                .replace('、', ',')   // 顿号 -> 英文逗号
                .replace('（', '(').replace('）', ')')
                .replace('【', '[').replace('】', ']')
                .replace('＿', ' ').replace('_', ' ')
                .replaceAll("\\s+", " ")
                .trim();
    }

    /** 文件名（去扩展名）归一化，作为歌名/歌手为空时的兜底 key */
    private static String fileNameKey(String path) {
        if (path == null) return "";
        String name = path;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) name = name.substring(slash + 1);
        int dot = name.lastIndexOf('.');
        if (dot > 0) name = name.substring(0, dot);
        return normalizeKey(name);
    }

    /** 音质优先级：无损 > 有损；数值越高越优先 */
    private static int qualityRank(String path) {
        String ext = "";
        if (path != null) {
            int dot = path.lastIndexOf('.');
            if (dot >= 0 && dot < path.length() - 1) {
                ext = path.substring(dot + 1).toLowerCase(Locale.ROOT);
            }
        }
        switch (ext) {
            case "flac": return 100;
            case "wav":  return 95;
            case "ape":  return 92;
            case "alac": return 90;
            case "m4a":  return 85;
            case "ogg":
            case "oga":  return 80;
            case "mp3":  return 70;
            case "aac":  return 60;
            case "wma":  return 50;
            case "opus": return 45;
            default:     return 30;
        }
    }

    /** 排除通话录音、语音备忘录等非音乐目录 */
    private static boolean isRecordingPath(String relativePath, String dataPath) {
        String p = ((relativePath == null ? "" : relativePath) + " "
                + (dataPath == null ? "" : dataPath)).toLowerCase(Locale.ROOT);
        String[] blocked = {
                "/recordings/", "call recordings", "/calls/", "/voicemail",
                "/voice/", "/录音/", "录音", "/whatsapp/", "/wechat/", "/weixin/"
        };
        for (String s : blocked) {
            if (p.contains(s)) return true;
        }
        return false;
    }
}
