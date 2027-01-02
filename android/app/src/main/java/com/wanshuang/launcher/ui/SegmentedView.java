package com.wanshuang.launcher.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import com.wanshuang.runtime.OverlayTheme;

/**
 * 分段切换控件（单选）：深色轨道 + 强调色滑块，切换时滑块滑动。
 * 自绘实现，保证和启动器主题一致，不受系统默认控件样式影响。
 */
public class SegmentedView extends View {

    public interface OnSelectedListener {
        void onSelected(int index);
    }

    private static final long ANIM_MS = 180L;

    private String[] labels = new String[0];
    private int selected = 0;
    private float selPos = 0f;
    private int pressedIndex = -1;
    private OnSelectedListener listener;
    private ValueAnimator animator;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    public SegmentedView(Context context) {
        super(context);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(dp(1f));
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        setClickable(true);
        setFocusable(true);
    }

    public void setLabels(String[] labels, int selected) {
        this.labels = labels == null ? new String[0] : labels;
        this.selected = Math.max(0, Math.min(selected, this.labels.length - 1));
        this.selPos = this.selected;
        this.pressedIndex = -1;
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < this.labels.length; i++) {
            if (i > 0) sb.append(" / ");
            sb.append(this.labels[i]);
        }
        setContentDescription(sb.toString());
        invalidate();
    }

    public void setOnSelectedListener(OnSelectedListener listener) {
        this.listener = listener;
    }

    public int getSelected() {
        return selected;
    }

    public void setSelected(int index, boolean animate) {
        if (index < 0 || index >= labels.length) return;
        selected = index;
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
        if (!animate) {
            selPos = index;
            invalidate();
            return;
        }
        animator = ValueAnimator.ofFloat(selPos, index);
        animator.setDuration(ANIM_MS);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(a -> {
            selPos = (float) a.getAnimatedValue();
            invalidate();
        });
        animator.start();
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private float inset() {
        return dp(3f);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(resolveSize((int) dp(200f), widthMeasureSpec),
                resolveSize((int) dp(40f), heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        float radius = dp(12f);
        float in = inset();
        float half = dp(0.5f);

        rect.set(half, half, w - half, h - half);
        fillPaint.setColor(OverlayTheme.TILE);
        canvas.drawRoundRect(rect, radius, radius, fillPaint);
        strokePaint.setColor(OverlayTheme.TILE_BORDER);
        canvas.drawRoundRect(rect, radius, radius, strokePaint);

        int n = labels.length;
        if (n == 0) return;
        float segW = (w - in * 2f) / n;
        float left = in + selPos * segW;
        rect.set(left, in, left + segW, h - in);
        fillPaint.setColor(OverlayTheme.ACCENT);
        canvas.drawRoundRect(rect, radius - in, radius - in, fillPaint);

        if (pressedIndex >= 0 && pressedIndex < n && pressedIndex != selected) {
            rect.set(in + pressedIndex * segW, in, in + (pressedIndex + 1) * segW, h - in);
            fillPaint.setColor(OverlayTheme.CONTROL_RIPPLE);
            canvas.drawRoundRect(rect, radius - in, radius - in, fillPaint);
        }

        textPaint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14,
                getResources().getDisplayMetrics()));
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float baseline = h / 2f - (fm.ascent + fm.descent) / 2f;
        for (int i = 0; i < n; i++) {
            float t = Math.max(0f, 1f - Math.abs(selPos - i));
            textPaint.setColor(OverlayTheme.lerp(OverlayTheme.TEXT2, OverlayTheme.ACCENT_ON, t));
            canvas.drawText(labels[i], in + segW * (i + 0.5f), baseline, textPaint);
        }
    }

    private int indexAt(float x) {
        int n = labels.length;
        if (n == 0 || x < 0 || x > getWidth()) return -1;
        float in = inset();
        float segW = (getWidth() - in * 2f) / n;
        int idx = (int) ((x - in) / segW);
        return Math.max(0, Math.min(n - 1, idx));
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pressedIndex = indexAt(event.getX());
                invalidate();
                return true;
            case MotionEvent.ACTION_UP: {
                int up = indexAt(event.getX());
                int down = pressedIndex;
                pressedIndex = -1;
                invalidate();
                if (up >= 0 && up == down) {
                    performClick();
                    if (up != selected) {
                        setSelected(up, true);
                        if (listener != null) listener.onSelected(up);
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                pressedIndex = -1;
                invalidate();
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
