package com.wanshuang.launcher.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import com.wanshuang.runtime.OverlayTheme;

/** 开关控件（44×24dp）：自绘，颜色跟随启动器主题，不受系统控件样式影响。 */
public class ToggleView extends View {

    public interface OnCheckedListener {
        void onChecked(boolean checked);
    }

    private static final long ANIM_MS = 160L;

    private boolean checked = false;
    private float pos = 0f;
    private ValueAnimator animator;
    private OnCheckedListener listener;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    public ToggleView(Context context) {
        super(context);
        setClickable(true);
        setFocusable(true);
    }

    public void setOnCheckedListener(OnCheckedListener listener) {
        this.listener = listener;
    }

    public boolean isChecked() {
        return checked;
    }

    public void setChecked(boolean value, boolean animate) {
        if (checked == value && (pos == (value ? 1f : 0f))) return;
        checked = value;
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
        float target = value ? 1f : 0f;
        if (!animate) {
            pos = target;
            invalidate();
            return;
        }
        animator = ValueAnimator.ofFloat(pos, target);
        animator.setDuration(ANIM_MS);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(a -> {
            pos = (float) a.getAnimatedValue();
            invalidate();
        });
        animator.start();
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(resolveSize((int) dp(44f), widthMeasureSpec),
                resolveSize((int) dp(24f), heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        float r = h / 2f;
        int off = OverlayTheme.withAlpha(OverlayTheme.TEXT3, 0.6f);
        paint.setColor(OverlayTheme.lerp(off, OverlayTheme.ACCENT, pos));
        rect.set(0, 0, w, h);
        canvas.drawRoundRect(rect, r, r, paint);

        float inset = dp(3f);
        float kr = r - inset;
        float cx = r + pos * (w - h);
        paint.setColor(0x33000000);
        canvas.drawCircle(cx, r + dp(1f), kr, paint);
        paint.setColor(0xFFFFFFFF);
        canvas.drawCircle(cx, r, kr, paint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                return true;
            case MotionEvent.ACTION_UP:
                performClick();
                setChecked(!checked, true);
                if (listener != null) listener.onChecked(checked);
                return true;
            case MotionEvent.ACTION_CANCEL:
                return true;
        }
        return super.onTouchEvent(event);
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
        super.onDetachedFromWindow();
    }
}
