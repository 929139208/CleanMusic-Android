package com.example.musicplayer;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.TextView;

/** 播放器主题：6 套配色（第 6 套「汽水黑」随封面动态变色），切换后整屏文字/背景/强调色一起变 */
public final class ThemeManager {
    public static final String PREF = "music_prefs";
    public static final String KEY = "theme_id";
    public static final int SODA = 5;   // 汽水黑（封面随色），默认主题

    public static final String[] NAMES = {
            "经典蓝", "奶油马卡龙", "薄荷奶绿", "香芋布丁", "蜜桃苏打", "汽水黑（封面随色）"
    };

    // 背景渐变（上 → 下）
    private static final int[] BG_TOP = {
            0xFF2E6FA8, 0xFFFFF1F6, 0xFFEAFBF3, 0xFFF3EEFF, 0xFFFFF4EA
    };
    private static final int[] BG_BOTTOM = {
            0xFF1B8078, 0xFFFFE0EC, 0xFFD3F2E4, 0xFFE4D9FF, 0xFFFFE2CC
    };
    // 主文字
    private static final int[] TEXT_MAIN = {
            0xFFFFFFFF, 0xFF5A3A4A, 0xFF2E5A4A, 0xFF4A3A6A, 0xFF5A402E
    };
    // 次文字
    private static final int[] TEXT_SUB = {
            0xAACCFFFF, 0xFF9A7585, 0xFF6A9B88, 0xFF8A7AA8, 0xFF9A7E68
    };
    // 强调色（切歌/功能字/进度条/选中）
    private static final int[] ACCENT = {
            0xFF82C9FF, 0xFFFF6B9D, 0xFF1FBF92, 0xFF9B6DFF, 0xFFFF914F
    };
    // 选中 tab / 胶囊底色
    private static final int[] CHIP = {
            0x33FFFFFF, 0x22FF6B9D, 0x2223BF92, 0x229B6DFF, 0x22FF914F
    };
    // 顶栏 / 底栏底色
    private static final int[] BAR = {
            0x33000000, 0x12FFFFFF, 0x12FFFFFF, 0x12FFFFFF, 0x12FFFFFF
    };
    // 底部播控栏外层（不透明浅色，避免叠出灰条）
    private static final int[] PALE_BAR = {
            0xFF1B6E70, 0xFFFFE7EF, 0xFFE2F7EC, 0xFFF0E9FF, 0xFFFFEBDC
    };
    // 爱心颜色
    private static final int[] HEART = {
            0xFFFF5252, 0xFFFF5C8A, 0xFFFF6B81, 0xFFFF6B9D, 0xFFFF5C7A
    };

    private static final int SODA_HEART = 0xFFFE2C55;

    private static int current = -1;
    private static boolean night = false;
    private static int[] dynamicBase = null;   // 汽水黑当前封面的 9 级色阶
    private static AmbientDrawable ambient = null;

    private ThemeManager() {}

    public static int get(Context c) {
        if (current < 0) {
            SharedPreferences p = c.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            current = p.getInt(KEY, SODA);
            night = p.getBoolean("night_mode", false);
        }
        return (current >= 0 && current < NAMES.length) ? current : SODA;
    }

    public static void set(Context c, int id) {
        current = id;
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putInt(KEY, id).apply();
    }

    public static boolean isNight() { return night; }
    public static void setNight(boolean v) { night = v; }

    /** 汽水黑：更新封面色阶与模糊氛围图；传入 null 恢复默认暖灰黑 */
    public static void setCoverPalette(int[] base9, android.graphics.Bitmap blurred, boolean animate) {
        if (ambient == null) ambient = new AmbientDrawable();
        ambient.setPalette(base9, blurred, animate);
        dynamicBase = ambient.baseColors();
    }

    public static AmbientDrawable ambient() {
        if (ambient == null) ambient = new AmbientDrawable();
        return ambient;
    }

    /** 当前生效的 9 级色阶（仅汽水黑模式返回非 null） */
    private static int[] activeBase(Context c) {
        if (get(c) != SODA || night) return null;
        if (dynamicBase == null) return CoverPalette.DEFAULT_BASE;
        return dynamicBase;
    }

    private static int sodaColor(int[] base, int index) {
        return base != null ? base[index] : CoverPalette.DEFAULT_BASE[index];
    }

    private static int sodaRgba(int[] base, int index, int alpha) {
        int col = sodaColor(base, index);
        return Color.argb(alpha, Color.red(col), Color.green(col), Color.blue(col));
    }

    public static int accent(Context c) {
        int[] base = activeBase(c);
        return base != null ? base[0] : ACCENT[get(c)];
    }

    public static int heart(Context c) {
        return activeBase(c) != null ? SODA_HEART : HEART[get(c)];
    }

    public static int textMain(Context c) {
        int[] base = activeBase(c);
        return base != null ? base[0] : (night ? 0xFFFFFFFF : TEXT_MAIN[get(c)]);
    }

    public static int textSub(Context c) {
        int[] base = activeBase(c);
        return base != null ? base[3] : (night ? 0xCCFFFFFF : TEXT_SUB[get(c)]);
    }

    /** 状态栏颜色：汽水黑随封面深色染色，夜间纯黑，其它主题沿用默认蓝 */
    public static int statusBar(Context c) {
        int[] base = activeBase(c);
        if (base != null) return sodaColor(base, 8);
        return night ? 0xFF0A0A0A : 0xFF1976D2;
    }

    /** 生成背景渐变 drawable（汽水黑返回动态氛围背景，夜间模式纯黑） */
    public static Drawable background(Context c) {
        if (night && get(c) != SODA) {
            return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{0xFF0A0A0A, 0xFF121212});
        }
        if (activeBase(c) != null) return ambient();
        int i = get(c);
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP[i], BG_BOTTOM[i]});
    }

    /** tab 选中/未选中背景 */
    public static GradientDrawable tabBg(Context c, boolean selected) {
        int i = get(c);
        int color;
        int[] base = activeBase(c);
        if (base != null) color = selected ? sodaRgba(base, 5, 0x94) : 0x00000000;
        else if (night) color = selected ? 0x44FFFFFF : 0x00000000;
        else color = selected ? CHIP[i] : 0x00000000;
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadii(new float[]{20, 20, 20, 20, 0, 0, 0, 0});
        return g;
    }

    /** 胶囊按钮底色 */
    public static GradientDrawable chip(Context c) {
        int i = get(c);
        int[] base = activeBase(c);
        GradientDrawable g = new GradientDrawable();
        g.setColor(base != null ? sodaRgba(base, 5, 0x94)
                : (night ? 0x2AFFFFFF : CHIP[i]));
        g.setCornerRadius(22f);
        return g;
    }

    /** 顶栏/列表头底色 */
    private static int barBg(Context c) {
        int[] base = activeBase(c);
        if (base != null) return sodaRgba(base, 6, 0x8C);   // rgba(base7, .55)
        return night ? 0x44000000 : BAR[get(c)];
    }

    /** 底部播控栏底色 */
    private static int bottomBarBg(Context c) {
        int[] base = activeBase(c);
        if (base != null) return sodaColor(base, 8);        // rgb(base9)
        return night ? 0xFF121212 : PALE_BAR[get(c)];
    }

    /** 把主题应用到整屏：遍历所有子 View 改文字色、背景、tint */
    public static void apply(Context c, View root) {
        if (root == null) return;
        int i = get(c);
        int main = textMain(c), sub = textSub(c), ac = accent(c);
        root.setBackground(background(c));
        if (activeBase(c) != null) root.invalidate();

        // 容器底色：tab 栏、列表头、底部播控栏
        int bar = barBg(c);
        parentBg(root, R.id.btnList, bar);
        parentBg(root, R.id.tvListName, bar);
        View btnPlay = root.findViewById(R.id.btnPlay);
        if (btnPlay != null) {
            // 按钮行 + 底部播控栏外层，两层都着色，避免浅色主题下露出半透明黑条
            if (btnPlay.getParent() instanceof View) {
                View row = (View) btnPlay.getParent();
                row.setBackgroundColor(bar);
                if (row.getParent() instanceof View) {
                    View b = (View) row.getParent();
                    b.setBackgroundColor(bottomBarBg(c));
                }
            }
        }

        walk(root, main, sub, ac, c);

        // 顶部 tab 重绘选中态
        int sel = -1;
        View p = root.findViewById(R.id.btnList);
        if (p != null && p.getParent() instanceof ViewGroup) {
            ViewGroup barGroup = (ViewGroup) p.getParent();
            for (int k = 0; k < barGroup.getChildCount(); k++) {
                View v = barGroup.getChildAt(k);
                if (v instanceof TextView && ((TextView) v).getTypeface() != null
                        && ((TextView) v).getTypeface().isBold()) sel = k;
            }
        }
        for (int k = 0; k < 3; k++) {
            View t = tabAt(root, k);
            if (t != null) t.setBackground(tabBg(c, k == sel));
        }
    }

    private static View tabAt(View root, int k) {
        int[] ids = {R.id.btnList, R.id.btnCategory, R.id.btnSearch};
        return root.findViewById(ids[k]);
    }

    private static void parentBg(View root, int childId, int color) {
        View v = root.findViewById(childId);
        if (v != null && v.getParent() instanceof View) {
            ((View) v.getParent()).setBackgroundColor(color);
        }
    }

    private static void walk(View v, int main, int sub, int ac, Context c) {
        if (v instanceof TextView) {
            TextView tv = (TextView) v;
            int id = v.getId();
            int color = main;
            if (id == R.id.tvArtist || id == R.id.lyricStatus || id == R.id.songArtist
                    || id == R.id.songDur || id == R.id.songIndex || id == R.id.btnClearHistory) {
                color = sub;
            } else if (id == R.id.btnRescan || id == R.id.btnPlayAll || id == R.id.btnMatch
                    || id == R.id.btnLocalMusic || id == R.id.btnFavorites || id == R.id.btnMore
                    || id == R.id.btnSearchLocal || id == R.id.btnSearchOnline
                    || id == R.id.btnSearchLossless
                    || id == R.id.btnPlay || id == R.id.btnPrev || id == R.id.btnNext) {
                color = ac;
            }
            tv.setTextColor(color);
            if (v instanceof EditText) {
                EditText et = (EditText) v;
                android.text.SpannableString hint =
                        new android.text.SpannableString(et.getHint() == null ? "" : et.getHint());
                hint.setSpan(new android.text.style.ForegroundColorSpan(sub),
                        0, hint.length(), android.text.Spanned.SPAN_INCLUSIVE_INCLUSIVE);
                et.setHint(hint);
            }
        } else if (v instanceof SeekBar) {
            SeekBar sb = (SeekBar) v;
            if (sb.getProgressDrawable() != null)
                sb.getProgressDrawable().setColorFilter(ac, PorterDuff.Mode.SRC_IN);
            if (sb.getThumb() != null) sb.getThumb().setColorFilter(ac, PorterDuff.Mode.SRC_IN);
        } else if (v instanceof ImageView) {
            int id = v.getId();
            if (id == R.id.btnOrder || id == R.id.btnMore)
                ((ImageView) v).setColorFilter(ac);
        }

        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int k = 0; k < g.getChildCount(); k++) walk(g.getChildAt(k), main, sub, ac, c);
        }
    }
}
