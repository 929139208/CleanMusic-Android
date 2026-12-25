package com.example.musicplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** LRC 歌词解析与逐行同步 */
public class Lrc {
    public static class Line {
        public long timeMs;
        public String text;
        public String translation; // 对应时间点的翻译歌词(可选)
        Line(long t, String s) { timeMs = t; text = s; }
    }

    private static final Pattern TAG = Pattern.compile("\\[(\\d{1,3}):(\\d{1,2}(?:\\.\\d{1,3})?)\\]");

    /** 歌词净化总开关，默认开；用户可在「更多功能」里关掉 */
    public static boolean purifyEnabled = true;

    /** 歌词净化：这些是制作信息/水印/广告，不是唱的词，直接丢掉 */
    private static final Pattern JUNK = Pattern.compile(
            // 制作信息行：行首是 2~6 字中文标签 + 冒号（合声/录音助理/混音工程/吉他solo 等），
            // 且冒号后不含常见歌词标点，判定为制作人员信息而非唱词
            "^\\s*[\\u4e00-\\u9fa5A-Za-z]{2,6}\\s*[:：]" +
            "|^\\s*(?:作词|作曲|编曲|演唱|监制|制作人|出品|发行|录音|混音|母带|吉他|贝斯|鼓|和声|策划|统筹|文案|词|曲|编|唱|OP|SP|原唱|翻唱)\\s*[:：]" +
            "|(?:^|[\\s:：])(?:作词|作曲|编曲|演唱|监制|制作人|出品|发行|录音|混音|母带|吉他|贝斯|鼓|和声|策划|统筹|文案|OP|SP)\\s*[:：]" +
            "|[a-zA-Z0-9.-]+\\.(?:com|cn|net|org|cc|me|tv)" +
            "|https?://|www\\." +
            "|(?:歌词|LRC|lrc)\\s*(?:由|by|提供|制作|编辑|同步)" +
            "|(?:QQ音乐|网易云音乐|酷狗音乐|汽水音乐|咪咕音乐|5sing|音乐巴士|歌词控)" +
            "|(?:©|℗|®)\\s*\\S+" +
            "|^[\\[\\]()（）【】《》\\s·・.。,_\\-—=+*#|/\\\\]+$",
            Pattern.CASE_INSENSITIVE);
    /** 缓存时用于标记翻译行的前缀，避免缓存丢失翻译 */
    public static final String TRANS_PREFIX = "<<译>>";

    private final List<Line> lines = new ArrayList<>();

    /** 判断是否为制作信息/水印/广告行（净化开关在播放器里控制是否调用） */
    public static boolean isJunk(String text) {
        if (text == null) return true;
        // 去掉 BOM/零宽空格/不换行空格（musicdl cleanlrc 思路），避免隐形字符导致的空白乱码行
        String clean = text.replace("\ufeff", "").replace("\u200b", "").replace("\u200c", "")
                .replace("\u200d", "").replace("\u2060", "").replace("\u00a0", " ").trim();
        if (clean.isEmpty()) return true;
        // 纯时间标签行（如 [03:21.00] 单独一行）不是歌词
        if (clean.matches("[\\[\\d:.]+\\]")) return true;
        return JUNK.matcher(clean).find();
    }

    public List<Line> getLines() { return lines; }

    public boolean isEmpty() { return lines.isEmpty(); }

    /** 解析标准 LRC：可能含多时间标签 [00:12.00][00:25.00]歌词 */
    public static Lrc parse(String lrcText) {
        Lrc result = new Lrc();
        if (lrcText == null || lrcText.isEmpty()) return result;
        String[] rows = lrcText.replace("\r", "").split("\n");
        for (String row : rows) {
            Matcher m = TAG.matcher(row);
            List<Long> times = new ArrayList<>();
            int end = 0;
            while (m.find()) {
                long min = Long.parseLong(m.group(1));
                double sec = Double.parseDouble(m.group(2));
                times.add((long) (min * 60000 + sec * 1000));
                end = m.end();
            }
            if (times.isEmpty()) continue;
            String text = row.substring(end).trim();
            // 去掉隐形字符（BOM/零宽空格等），它们会造成歌词行显示空白或乱码
            text = text.replace("\ufeff", "").replace("\u200b", "").replace("\u200c", "")
                    .replace("\u200d", "").replace("\u2060", "").replace("\u00a0", " ").trim();
            if (text.isEmpty() || (purifyEnabled && isJunk(text))) continue;
            // 缓存里的翻译行：<<译>>译文，挂到相同时间的原文行
            if (text.startsWith(TRANS_PREFIX)) {
                String trans = text.substring(TRANS_PREFIX.length());
                for (long t : times) result.addTranslation(t, trans);
                continue;
            }
            for (long t : times) {
                result.lines.add(new Line(t, text));
            }
        }
        Collections.sort(result.lines, new Comparator<Line>() {
            @Override public int compare(Line a, Line b) {
                return Long.compare(a.timeMs, b.timeMs);
            }
        });
        return result;
    }

    /** 解析缓存时：把某个时间点的翻译挂到对应原文行 */
    public void addTranslation(long timeMs, String trans) {
        int idx = indexAt(timeMs, 250);
        if (idx >= 0 && lines.get(idx).translation == null) {
            lines.get(idx).translation = trans;
        }
    }

    /** 合并翻译歌词：按时间轴把翻译挂到对应原文行 */
    public void mergeTranslation(String tlyricText) {
        Lrc t = parse(tlyricText);
        if (t.isEmpty()) return;
        for (Line tl : t.lines) {
            int idx = indexAt(tl.timeMs, 250);
            if (idx >= 0 && lines.get(idx).translation == null) {
                lines.get(idx).translation = tl.text;
            }
        }
    }

    /** 返回当前时间所在的行索引，-1 表示还没到第一行 */
    public int indexAt(long curMs) {
        return indexAt(curMs, 0);
    }

    private int indexAt(long curMs, long tolerance) {
        int lo = 0, hi = lines.size() - 1, ans = -1;
        while (lo <= hi) {
            int mid = (lo + hi) / 2;
            if (lines.get(mid).timeMs <= curMs + tolerance) {
                ans = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return ans;
    }
}
