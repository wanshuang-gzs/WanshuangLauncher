package com.wanshuang.launcher.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.view.View;

/** 圆形关闭按钮：自绘的 ×，不依赖字体里的符号字形。 */
public class CloseIconView extends View {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public CloseIconView(Context context) {
        super(context);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(com.wanshuang.runtime.OverlayTheme.CONTROL);
        setBackground(bg);
        OverlayUi.applyRipple(this, com.wanshuang.runtime.OverlayTheme.CONTROL_RIPPLE);
        setClickable(true);
        setFocusable(true);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(dp(2f));
        paint.setColor(com.wanshuang.runtime.OverlayTheme.TEXT);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int def = (int) dp(32f);
        setMeasuredDimension(resolveSize(def, widthMeasureSpec), resolveSize(def, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float c = Math.min(getWidth(), getHeight()) / 2f;
        float s = dp(4.5f);
        canvas.drawLine(c - s, c - s, c + s, c + s, paint);
        canvas.drawLine(c + s, c - s, c - s, c + s, paint);
    }
}
