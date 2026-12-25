package com.example.musicplayer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.BitmapShader;
import android.util.AttributeSet;
import android.view.View;

/**
 * 液态玻璃风黑胶唱片封面：一个缓慢旋转的唱片盘 + 中心圆封面。
 * Path / Matrix / RectF 全部复用成员对象，避免每帧分配；30fps 慢速旋转足够顺滑。
 */
public class VinylView extends View {
    private Bitmap cover;
    private final RectF shineArc = new RectF();
    private final Path coverClip = new Path();
    private final Matrix coverMatrix = new Matrix();
    private final Paint disc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint groove = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint coverPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean clipDirty = true;
    private float angle = 0f;
    private boolean spinning = false;
    private long lastFrame = 0L;

    public VinylView(Context c) { super(c); init(); }
    public VinylView(Context c, AttributeSet a) { super(c, a); init(); }
    public VinylView(Context c, AttributeSet a, int s) { super(c, a, s); init(); }

    private void init() {
        setWillNotDraw(false);
        disc.setColor(0xFF1A1A1F);
        groove.setColor(0xFF3A3A42);
        groove.setStyle(Paint.Style.STROKE);
        groove.setStrokeWidth(1.2f);
        label.setColor(0xFFFF6B9D);
        coverPaint.setStyle(Paint.Style.FILL);
        shine.setColor(0x22FFFFFF);
        shine.setStyle(Paint.Style.STROKE);
        shine.setStrokeWidth(3f);
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        clipDirty = true;
    }

    public void setCover(Bitmap b) {
        cover = b;
        coverPaint.setShader(b != null
                ? new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) : null);
        invalidate();
    }

    public void setSpinning(boolean on) {
        if (spinning == on) return;
        spinning = on;
        if (on) {
            lastFrame = System.currentTimeMillis();
            post(this::tick);
        }
        invalidate();
    }

    private void tick() {
        if (!spinning) return;
        long now = System.currentTimeMillis();
        float dt = Math.min(64, now - lastFrame);
        lastFrame = now;
        angle = (angle + dt * 0.036f) % 360f;   // 约 36°/秒，慢速旋转
        invalidate();
        postDelayed(this::tick, 33);   // 30fps 足够顺滑，主线程开销减半
    }

    @Override protected void onDraw(Canvas c) {
        super.onDraw(c);
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float cx = w / 2f, cy = h / 2f;
        float r = Math.min(w, h) / 2f * 0.94f;

        c.save();
        c.rotate(angle, cx, cy);

        // 唱片盘
        c.drawCircle(cx, cy, r, disc);
        // 沟槽：同心圆
        for (float rr = r * 0.44f; rr < r * 0.97f; rr += Math.max(6f, r * 0.045f)) {
            c.drawCircle(cx, cy, rr, groove);
        }
        // 中心标签（封面底）
        float lr = r * 0.40f;
        c.drawCircle(cx, cy, lr, label);
        // 封面：圆形裁剪到中心标签
        if (cover != null && cover.getWidth() > 0 && coverPaint.getShader() != null) {
            float cr = lr * 0.92f;
            if (clipDirty) {
                coverClip.reset();
                coverClip.addCircle(cx, cy, cr, Path.Direction.CCW);
                clipDirty = false;
            }
            c.save();
            c.clipPath(coverClip);
            float scale = (cr * 2f) / Math.min(cover.getWidth(), cover.getHeight());
            coverMatrix.setScale(scale, scale);
            coverMatrix.postTranslate(cx - cover.getWidth() * scale / 2f,
                    cy - cover.getHeight() * scale / 2f);
            coverPaint.getShader().setLocalMatrix(coverMatrix);
            c.drawCircle(cx, cy, cr, coverPaint);
            c.restore();
        }
        // 中心轴孔
        c.drawCircle(cx, cy, r * 0.045f, disc);
        c.restore();

        // 玻璃高光（不随旋转）
        shineArc.set(cx - r, cy - r, cx + r, cy + r);
        c.drawArc(shineArc, 200, 60, false, shine);
    }
}
