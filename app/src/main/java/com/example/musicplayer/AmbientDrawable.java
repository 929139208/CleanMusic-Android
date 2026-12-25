package com.example.musicplayer;

import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

/**
 * 汽水黑主题背景：封面模糊光晕 + 9 级色阶渐变遮罩。
 * 作为 root 的 background 使用，无需修改任何布局 XML，横屏/平板布局自动适配。
 */
public final class AmbientDrawable extends Drawable {

    private static final float AMBIENT_OP = 0.48f;   // 对齐电脑版 --amb-op: .48

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final int[] base = new int[9];
    private final GradientHolder bg = new GradientHolder();
    private Bitmap blurred;
    private float coverOpacity = 0f;
    private float targetOpacity = 0f;
    private ValueAnimator anim;

    public AmbientDrawable() {
        System.arraycopy(CoverPalette.DEFAULT_BASE, 0, base, 0, 9);
        updateGradient();
    }

    /** 更新封面与色阶；有封面时 700ms 淡入，与电脑版 transition .7s ease 一致 */
    public void setPalette(int[] colors, Bitmap blurBitmap, boolean animate) {
        int[] next = (colors != null && colors.length == 9) ? colors : CoverPalette.DEFAULT_BASE;
        boolean same = (blurBitmap != null) == (blurred != null);
        if (same) for (int i = 0; i < 9; i++) if (base[i] != next[i]) { same = false; break; }
        if (same) return;   // 同封面不重复触发淡入动画
        if (anim != null) { anim.cancel(); anim = null; }
        System.arraycopy(next, 0, base, 0, 9);
        blurred = blurBitmap;
        targetOpacity = (blurBitmap != null) ? AMBIENT_OP : 0f;
        updateGradient();
        if (animate && targetOpacity != coverOpacity) {
            anim = ValueAnimator.ofFloat(coverOpacity, targetOpacity);
            anim.setDuration(700);
            anim.addUpdateListener(a -> {
                coverOpacity = (Float) a.getAnimatedValue();
                invalidateSelf();
            });
            anim.start();
        } else {
            coverOpacity = targetOpacity;
            invalidateSelf();
        }
    }

    public int[] baseColors() { return base; }

    private void updateGradient() {
        bg.main = base[7];   // --main: rgb(base8)
        bg.veil = Color.argb(122, Color.red(base[8]), Color.green(base[8]), Color.blue(base[8]));
        bg.top = base[6];    // --top: rgb(base7)
        bg.bottom = base[8]; // --side / --bar: rgb(base9)
        bg.setColors(new int[]{bg.top, bg.bottom});
    }

    @Override public void draw(Canvas c) {
        Rect b = getBounds();
        if (b.isEmpty()) return;

        // 1) 9 级色阶底色（base7 → base9）
        bg.applyBounds(b);
        bg.draw(c);

        // 2) 封面模糊光晕（放大 1.15 倍居中裁切，模拟 CSS blur(85px) scale(1.15)）
        if (blurred != null && coverOpacity > 0.005f) {
            float scale = Math.max(b.width() / (float) blurred.getWidth(),
                    b.height() / (float) blurred.getHeight()) * 1.15f;
            int w = Math.max(1, (int) (blurred.getWidth() * scale));
            int h = Math.max(1, (int) (blurred.getHeight() * scale));
            int left = b.centerX() - w / 2, top = b.centerY() - h / 2;
            Rect dst = new Rect(left, top, left + w, top + h);
            paint.setShader(null);
            paint.setColor(Color.WHITE);
            paint.setAlpha(Math.round(255 * coverOpacity));
            c.drawBitmap(blurred, null, dst, paint);
        }

        // 3) 渐变遮罩：顶部半透明 base9 → 88% 处不透明 base8，保证文字对比度
        paint.setAlpha(255);
        paint.setShader(new LinearGradient(0, b.top, 0, b.bottom,
                new int[]{bg.veil, bg.main}, new float[]{0f, .88f}, Shader.TileMode.CLAMP));
        c.drawRect(b, paint);
        paint.setShader(null);
    }

    @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter cf) { paint.setColorFilter(cf); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.OPAQUE; }
    @Override public void onBoundsChange(Rect bounds) { super.onBoundsChange(bounds); invalidateSelf(); }

    private static final class GradientHolder extends android.graphics.drawable.GradientDrawable {
        int main, veil, top, bottom;
        GradientHolder() { super(Orientation.TOP_BOTTOM, new int[]{0xFF2B2624, 0xFF312C2A}); }
        void applyBounds(Rect b) {
            setBounds(b.left, b.top, b.right, b.bottom);
        }
    }
}
