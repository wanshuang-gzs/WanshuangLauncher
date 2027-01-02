package com.wanshuang.launcher.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

import com.wanshuang.runtime.OverlayTheme;

/** 细进度条：展示游戏内存占分配上限的比例。 */
public class MeterView extends View {

    private float fraction = 0f;
    private int color = OverlayTheme.ACCENT;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    public MeterView(Context context) {
        super(context);
    }

    public void setFraction(float value) {
        float v = Math.max(0f, Math.min(1f, value));
        if (v != fraction) {
            fraction = v;
            invalidate();
        }
    }

    public void setColor(int value) {
        if (value != color) {
            color = value;
            invalidate();
        }
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(resolveSize((int) dp(120f), widthMeasureSpec),
                resolveSize((int) dp(6f), heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        float r = h / 2f;
        rect.set(0, 0, w, h);
        paint.setColor(OverlayTheme.TILE_BORDER);
        canvas.drawRoundRect(rect, r, r, paint);
        if (fraction <= 0f) return;
        rect.set(0, 0, Math.max(h, w * fraction), h);
        paint.setColor(color);
        canvas.drawRoundRect(rect, r, r, paint);
    }
}
