package com.example.musicplayer;

import android.graphics.Bitmap;
import android.graphics.Color;

/**
 * 封面取色 → 9 级色阶 + 模糊氛围图。
 * 与电脑版 CleanMusic 的 applyCoverColors 算法保持一致（32×32 降采样 + HSL 色阶），
 * 保证手机与电脑在播放同一首歌时色调一致。
 */
public final class CoverPalette {

    /** 无封面时的默认汽水黑 9 级色阶（对应电脑版 --color-base-1..9） */
    public static final int[] DEFAULT_BASE = {
            argb("238,235,233"), argb("215,211,208"), argb("186,181,178"),
            argb("152,146,142"), argb("118,112,108"), argb("87,81,78"),
            argb("68,61,58"),    argb("49,44,42"),    argb("43,38,36")
    };
    public static final int DEFAULT_GLOW = 0xFFDCD7D2;

    private static final float[] LIGHTS = {.94f, .84f, .74f, .63f, .52f, .42f, .32f, .21f, .12f};
    private static final float[] SAT_SCALE = {.28f, .42f, .55f, .68f, .78f, .88f, .95f, 1f, 1f};

    public static final class Result {
        public final int[] base = new int[9];
        public int glow = DEFAULT_GLOW;
        public Bitmap blurred = null;
        public Result() { System.arraycopy(DEFAULT_BASE, 0, base, 0, 9); }
    }

    private CoverPalette() {}

    private static int argb(String rgb) {
        String[] p = rgb.split(",");
        return Color.rgb(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]));
    }

    /** 从封面生成 9 级色阶与模糊氛围位图；返回 null 表示无效封面 */
    public static Result from(Bitmap src) {
        if (src == null || src.isRecycled() || src.getWidth() <= 0 || src.getHeight() <= 0) return null;
        Result out = new Result();
        try {
            Bitmap small = Bitmap.createScaledBitmap(src, 32, 32, true);
            int[] px = new int[32 * 32];
            small.getPixels(px, 0, 32, 0, 0, 32, 32);
            double r = 0, g = 0, b = 0, w = 0;
            for (int c : px) {
                int R = Color.red(c), G = Color.green(c), B = Color.blue(c);
                int mx = Math.max(R, Math.max(G, B));
                int mn = Math.min(R, Math.min(G, B));
                if (mx < 22 || mn > 248) continue;
                float sat = mx > 0 ? (mx - mn) / (float) mx : 0f;
                float k = 0.25f + sat * 2.2f;
                r += R * k; g += G * k; b += B * k; w += k;
            }
            float H = 28f, S0 = 0.18f;
            if (w > 0) {
                float[] hsl = rgbToHsl((float) (r / w), (float) (g / w), (float) (b / w));
                H = hsl[0];
                S0 = Math.max(0.18f, Math.min(0.62f, hsl[1] * 1.15f));
            }
            for (int i = 0; i < 9; i++) {
                out.base[i] = hslToRgb(H, Math.min(0.85f, S0 * SAT_SCALE[i]), LIGHTS[i]);
            }
            out.glow = hslToRgb(H, Math.min(0.85f, S0 * 0.85f), 0.55f);
            if (small != src) small.recycle();
        } catch (Throwable ignored) {
            return new Result();
        }
        out.blurred = blur(src, 48, 5);
        return out;
    }

    private static float[] rgbToHsl(float r, float g, float b) {
        r /= 255f; g /= 255f; b /= 255f;
        float mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
        float d = mx - mn, l = (mx + mn) / 2f, s = 0f, h = 0f;
        if (d > 0) {
            s = d / (1f - Math.abs(2f * l - 1f));
            if (mx == r) h = 60f * (((g - b) / d) % 6f);
            else if (mx == g) h = 60f * ((b - r) / d + 2f);
            else h = 60f * ((r - g) / d + 4f);
            if (h < 0) h += 360f;
        }
        return new float[]{h, s, l};
    }

    private static int hslToRgb(float h, float s, float l) {
        float c = (1f - Math.abs(2f * l - 1f)) * s;
        float x = c * (1f - Math.abs(((h / 60f) % 2f) - 1f));
        float m = l - c / 2f;
        float rr = 0, gg = 0, bb = 0;
        if (h < 60) { rr = c; gg = x; }
        else if (h < 120) { rr = x; gg = c; }
        else if (h < 180) { gg = c; bb = x; }
        else if (h < 240) { gg = x; bb = c; }
        else if (h < 300) { rr = x; bb = c; }
        else { rr = c; bb = x; }
        return Color.rgb(Math.round((rr + m) * 255f),
                Math.round((gg + m) * 255f),
                Math.round((bb + m) * 255f));
    }

    /** 低分辨率缩略图 + 多轮 box blur，生成柔和氛围底图（48×48 仅约 9KB，耗时 <2ms） */
    private static Bitmap blur(Bitmap src, int size, int radius) {
        try {
            Bitmap tiny = Bitmap.createScaledBitmap(src, size, size, true);
            int[] pixels = new int[size * size];
            tiny.getPixels(pixels, 0, size, 0, 0, size, size);
            int[] tmp = new int[pixels.length];
            for (int pass = 0; pass < 3; pass++) {
                boxBlurHorizontal(pixels, tmp, size, radius);
                boxBlurVertical(tmp, pixels, size, radius);
            }
            tiny.setPixels(pixels, 0, size, 0, 0, size, size);
            return tiny;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void boxBlurHorizontal(int[] src, int[] dst, int size, int radius) {
        int div = radius * 2 + 1;
        for (int y = 0; y < size; y++) {
            int row = y * size;
            int sr = 0, sg = 0, sb = 0;
            for (int k = -radius; k <= radius; k++) {
                int c = src[row + clamp(k, size)];
                sr += Color.red(c); sg += Color.green(c); sb += Color.blue(c);
            }
            for (int x = 0; x < size; x++) {
                dst[row + x] = Color.rgb(sr / div, sg / div, sb / div);
                int outC = src[row + clamp(x - radius, size)];
                int inC = src[row + clamp(x + radius + 1, size)];
                sr += Color.red(inC) - Color.red(outC);
                sg += Color.green(inC) - Color.green(outC);
                sb += Color.blue(inC) - Color.blue(outC);
            }
        }
    }

    private static void boxBlurVertical(int[] src, int[] dst, int size, int radius) {
        int div = radius * 2 + 1;
        for (int x = 0; x < size; x++) {
            int sr = 0, sg = 0, sb = 0;
            for (int k = -radius; k <= radius; k++) {
                int c = src[clamp(k, size) * size + x];
                sr += Color.red(c); sg += Color.green(c); sb += Color.blue(c);
            }
            for (int y = 0; y < size; y++) {
                dst[y * size + x] = Color.rgb(sr / div, sg / div, sb / div);
                int outC = src[clamp(y - radius, size) * size + x];
                int inC = src[clamp(y + radius + 1, size) * size + x];
                sr += Color.red(inC) - Color.red(outC);
                sg += Color.green(inC) - Color.green(outC);
                sb += Color.blue(inC) - Color.blue(outC);
            }
        }
    }

    private static int clamp(int v, int size) {
        return v < 0 ? 0 : (v >= size ? size - 1 : v);
    }
}
