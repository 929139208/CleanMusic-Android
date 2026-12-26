package com.example.musicplayer;

import android.app.Activity;
import android.app.UiModeManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsSeekBar;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

/**
 * 电视 / 遥控器适配。
 *
 * 原界面是按「手指触摸」设计的：所有按钮都是普通 TextView / ImageView，
 * 默认不可聚焦，遥控器的方向键找不到焦点，确认键也没有落点，因此看起来「遥控不了」。
 *
 * 这里做三件事，完全不改动播放、音源与界面业务逻辑：
 * 1) 给所有可点击控件补上可聚焦 + 白色描边的焦点高亮；
 * 2) 把遥控器媒体键映射到播放控制（播放暂停 / 上一首 / 下一首 / 快进快退 / 菜单）；
 * 3) 电视模式下放大界面文字，适应远距离观看。
 */
public final class TvSupport {
    private TvSupport() {}

    private static Boolean tvCache;

    /** 电视 / 无触摸屏设备：用于决定是否放大字号 */
    public static boolean isTv(Context c) {
        if (tvCache != null) return tvCache;
        boolean tv = false;
        try {
            UiModeManager ui = (UiModeManager) c.getSystemService(Context.UI_MODE_SERVICE);
            if (ui != null && ui.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION) tv = true;
        } catch (Throwable ignored) {}
        if (!tv) {
            try {
                PackageManager pm = c.getPackageManager();
                if (pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) tv = true;
                // 投影仪 / 电视盒子通常不声明触摸屏
                else if (!pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)) tv = true;
            } catch (Throwable ignored) {}
        }
        tvCache = tv;
        return tv;
    }

    /** 遥控器按键需要调用的播放能力，由 Activity 实现 */
    public interface Keys {
        void togglePlay();
        void next();
        void prev();
        void seekBy(int ms);
        void openMenu();
    }

    /** 必须在 bindViews()（已设置好所有点击监听）之后调用 */
    public static boolean install(Activity act) {
        boolean tv = isTv(act);
        final View root = act.findViewById(android.R.id.content);
        walk(root, tv);

        // 三个列表：允许方向键上下移动选中行，并给选中行加高亮
        int[] lists = {R.id.lvSongs, R.id.lvSheets, R.id.lvSearch};
        for (int id : lists) {
            ListView lv = act.findViewById(id);
            if (lv == null) continue;
            lv.setFocusable(true);
            lv.setSelector(cursor(act));
        }

        // 首次进入给一个确定的起始焦点，避免方向键按下却找不到焦点
        if (root != null) root.post(() -> {
            if (act.getCurrentFocus() == null) {
                View first = act.findViewById(R.id.btnList);
                if (first != null && first.getVisibility() == View.VISIBLE) first.requestFocus();
            }
        });
        return tv;
    }

    private static void walk(View v, boolean tv) {
        if (v == null) return;
        if (tv && v instanceof TextView && !Boolean.TRUE.equals(v.getTag(R.id.tv_scaled))) {
            v.setTag(R.id.tv_scaled, Boolean.TRUE);
            scale((TextView) v);
        }
        // EditText 必须保持 focusableInTouchMode，跳过；SeekBar 本身可聚焦但不明显
        if (!(v instanceof EditText) && (v.isClickable() || v instanceof AbsSeekBar)) makeFocusable(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) walk(g.getChildAt(i), tv);
        }
    }

    /** 给单个控件补焦点与高亮；动态创建的控件（搜索历史 chip 等）也调用它 */
    public static void makeFocusable(View v) {
        if (v == null || Boolean.TRUE.equals(v.getTag(R.id.tv_focus_done))) return;
        v.setTag(R.id.tv_focus_done, Boolean.TRUE);
        v.setFocusable(true);
        v.setFocusableInTouchMode(false);
        v.setTag(R.id.tv_focus_bg, v.getBackground());
        v.setOnFocusChangeListener((view, has) -> {
            if (has) {
                view.setBackground(cursor(view.getContext()));
                view.animate().scaleX(1.05f).scaleY(1.05f).setDuration(110).start();
            } else {
                Object saved = view.getTag(R.id.tv_focus_bg);
                view.setBackground(saved instanceof Drawable ? (Drawable) saved : null);
                view.animate().scaleX(1f).scaleY(1f).setDuration(110).start();
            }
        });
    }

    /** switchTab() 会重设 tab 背景，重设后调用本方法把焦点高亮补回去 */
    public static void highlight(View v) {
        if (v == null || !v.isFocused()) return;
        Drawable bg = v.getBackground();
        if (!(bg instanceof CursorDrawable)) v.setTag(R.id.tv_focus_bg, bg);
        v.setBackground(cursor(v.getContext()));
    }

    /** 列表项 / 动态布局 inflate 后放大其中文字；复用视图只放大一次 */
    public static void scaleItem(View v) {
        if (v == null || !isTv(v.getContext())) return;
        if (Boolean.TRUE.equals(v.getTag(R.id.tv_scaled))) return;
        v.setTag(R.id.tv_scaled, Boolean.TRUE);
        scaleTree(v);
    }

    private static void scaleTree(View v) {
        if (v instanceof TextView && !Boolean.TRUE.equals(v.getTag(R.id.tv_scaled))) {
            v.setTag(R.id.tv_scaled, Boolean.TRUE);
            scale((TextView) v);
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) scaleTree(g.getChildAt(i));
        }
    }

    /** 小字放大明显，大字只微调，避免撑破按钮 */
    private static void scale(TextView t) {
        float px = t.getTextSize();
        if (px <= 0) return;
        float sp = px / t.getResources().getDisplayMetrics().scaledDensity;
        float factor = sp >= 20f ? 1.08f : (sp >= 17f ? 1.18f : 1.4f);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px * factor);
    }

    private static CursorDrawable cursor(Context c) {
        CursorDrawable d = new CursorDrawable();
        d.setColor(0x33FFFFFF);
        d.setStroke(dp(c, 3), 0xFFFFFFFF);
        d.setCornerRadius(dp(c, 8));
        return d;
    }

    private static int dp(Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 用专用子类区分「焦点高亮背景」和控件自身背景 */
    private static final class CursorDrawable extends GradientDrawable {}

    /** 遥控器按键；typing=true 表示正在输入框打字，此时不抢空格键 */
    public static boolean onKey(Keys cb, KeyEvent e, boolean typing) {
        if (cb == null || e == null || e.getAction() != KeyEvent.ACTION_DOWN) return false;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                cb.togglePlay(); return true;
            case KeyEvent.KEYCODE_SPACE:
                if (typing) return false;
                cb.togglePlay(); return true;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                cb.next(); return true;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                cb.prev(); return true;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                cb.seekBy(10000); return true;
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                cb.seekBy(-10000); return true;
            case KeyEvent.KEYCODE_MENU:
                cb.openMenu(); return true;
            default:
                return false;
        }
    }
}
