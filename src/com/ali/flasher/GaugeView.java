package com.ali.flasher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/** Animated circular gauge (0..100, or indeterminate pulse when percent < 0). */
public class GaugeView extends View {
    private float percent = 0;
    private String centerText = "0%";
    private String subText = "";
    private int color = 0xFFB366FF;
    private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sub = new Paint(Paint.ANTI_ALIAS_FLAG);
    private ValueAnimator animator;

    public GaugeView(Context c) {
        super(c);
        arc.setStyle(Paint.Style.STROKE);
        arc.setStrokeCap(Paint.Cap.ROUND);
        track.setStyle(Paint.Style.STROKE);
        track.setStrokeCap(Paint.Cap.ROUND);
        track.setColor(0xFF2A1B3D);
        text.setColor(0xFFFFFFFF);
        text.setTextAlign(Paint.Align.CENTER);
        text.setFakeBoldText(true);
        sub.setColor(0xFFB8A6D9);
        sub.setTextAlign(Paint.Align.CENTER);
    }

    public void setPercent(float p, String center, String subLabel) {
        centerText = center == null ? "" : center;
        subText = subLabel == null ? "" : subLabel;
        float target = Float.isNaN(p) ? 0 : Math.max(0, Math.min(100, p));
        if (animator != null) animator.cancel();
        animator = ValueAnimator.ofFloat(percent, target);
        animator.setDuration(450);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) {
                percent = (Float) a.getAnimatedValue();
                invalidate();
            }
        });
        animator.start();
        invalidate();
    }

    public void setColor(int c) { color = c; invalidate(); }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth(), h = getHeight();
        float size = Math.min(w, h);
        float stroke = size * 0.085f;
        arc.setStrokeWidth(stroke);
        arc.setColor(color);
        track.setStrokeWidth(stroke);
        RectF oval = new RectF((w - size) / 2 + stroke, (h - size) / 2 + stroke,
                (w + size) / 2 - stroke, (h + size) / 2 - stroke);
        canvas.drawArc(oval, 135, 270, false, track);
        canvas.drawArc(oval, 135, 270 * percent / 100f, false, arc);
        text.setTextSize(size * 0.24f);
        canvas.drawText(centerText, w / 2, h / 2 + size * 0.06f, text);
        sub.setTextSize(size * 0.085f);
        canvas.drawText(subText, w / 2, h / 2 + size * 0.19f, sub);
    }
}

/** Rounded horizontal bar with animated fill. */
class BarView extends View {
    private float fraction = 0;
    private int color = 0xFF8B5CF6;
    private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private ValueAnimator animator;

    BarView(Context c) {
        super(c);
        bg.setColor(0xFF2A1B3D);
        fg.setColor(color);
    }

    void setFraction(float f, int c) {
        color = c;
        fg.setColor(c);
        float target = Float.isNaN(f) ? 0 : Math.max(0, Math.min(1, f));
        if (animator != null) animator.cancel();
        animator = ValueAnimator.ofFloat(fraction, target);
        animator.setDuration(500);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) {
                fraction = (Float) a.getAnimatedValue();
                invalidate();
            }
        });
        animator.start();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float h = getHeight(), w = getWidth();
        RectF all = new RectF(0, 0, w, h);
        canvas.drawRoundRect(all, h / 2, h / 2, bg);
        if (fraction > 0.005f) {
            float fillW = Math.max(h, w * fraction);
            boolean rtl = getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            RectF fill = rtl
                    ? new RectF(w - fillW, 0, w, h)
                    : new RectF(0, 0, fillW, h);
            canvas.drawRoundRect(fill, h / 2, h / 2, fg);
        }
    }
}
