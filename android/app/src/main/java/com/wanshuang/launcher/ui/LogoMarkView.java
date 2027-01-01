package com.wanshuang.launcher.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

import com.wanshuang.launcher.R;
import com.wanshuang.runtime.OverlayTheme;

/**
 * 晚霜 Logo 标记。可带圆形深色底板（游戏内右上角的中控入口），也可只画标记（面板标题旁）。
 * 资源里的 logo.png 四周留有大片透明边，这里按不透明区域裁切后再绘制，避免标记显得过小。
 */
public class LogoMarkView extends View {

    private static Bitmap cachedMark;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Path clipPath = new Path();
    private final RectF dst = new RectF();

    private boolean showPlate = true;
    private boolean active = false;

    public LogoMarkView(Context context) {
        super(context);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(dp(1f));
        setClickable(true);
        setFocusable(true);
    }

    public void setShowPlate(boolean value) {
        showPlate = value;
        invalidate();
    }

    /** 激活态（中控面板打开时）：底板加深、描边换成强调色。 */
    public void setActive(boolean value) {
        if (active != value) {
            active = value;
            invalidate();
        }
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int def = (int) dp(44f);
        setMeasuredDimension(resolveSize(def, widthMeasureSpec), resolveSize(def, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        float c = Math.min(w, h) / 2f;
        float half = dp(0.5f);

        if (showPlate) {
            fillPaint.setColor(active ? 0xF0101220 : 0xB3101220);
            canvas.drawCircle(c, c, c - half, fillPaint);
            strokePaint.setColor(active ? OverlayTheme.ACCENT : 0x2EFFFFFF);
            canvas.drawCircle(c, c, c - half, strokePaint);
        }

        Bitmap mark = mark(getContext());
        if (mark == null) return;
        float side = showPlate ? c * 1.04f : c * 2f;
        dst.set(c - side / 2f, c - side / 2f, c + side / 2f, c + side / 2f);
        float radius = side * 0.2f;
        clipPath.reset();
        clipPath.addRoundRect(dst, radius, radius, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clipPath);
        canvas.drawBitmap(mark, null, dst, bitmapPaint);
        canvas.restore();
    }

    private static synchronized Bitmap mark(Context context) {
        if (cachedMark == null) {
            Bitmap src = BitmapFactory.decodeResource(context.getResources(), R.drawable.logo);
            cachedMark = src == null ? null : cropToOpaque(src);
        }
        return cachedMark;
    }

    /** 裁到不透明区域的最小正方形（居中）。 */
    private static Bitmap cropToOpaque(Bitmap src) {
        int w = src.getWidth();
        int h = src.getHeight();
        int[] px = new int[w * h];
        src.getPixels(px, 0, w, 0, 0, w, h);
        int minX = w, minY = h, maxX = -1, maxY = -1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                if ((px[row + x] >>> 24) > 8) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }
        if (maxX < 0) return src;
        int side = Math.max(maxX - minX + 1, maxY - minY + 1);
        int left = Math.max(0, Math.min((minX + maxX) / 2 - side / 2, w - side));
        int top = Math.max(0, Math.min((minY + maxY) / 2 - side / 2, h - side));
        return Bitmap.createBitmap(src, left, top, side, side);
    }
}
