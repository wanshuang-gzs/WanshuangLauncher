package com.wanshuang.launcher.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.wanshuang.runtime.OverlayTheme;

/**
 * 游戏内悬浮界面的通用构件工厂：统一圆角、字号、配色和按压反馈。
 * 全部用代码构建，不依赖 XML，方便在 :game 进程里直接用。
 */
public final class OverlayUi {

    public static final int SECONDARY = 0;
    public static final int PRIMARY = 1;
    public static final int DANGER = 2;

    private OverlayUi() {}

    public static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    /** 圆角矩形背景；stroke 为 0 时不描边。 */
    public static GradientDrawable shape(Context c, int fill, float radiusDp, int stroke, float strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fill);
        d.setCornerRadius(dp(c, radiusDp));
        if (stroke != 0 && strokeDp > 0) d.setStroke(dp(c, strokeDp), stroke);
        return d;
    }

    /** 给带 GradientDrawable 背景的 View 加上贴合自身形状的水波纹按压反馈。 */
    public static void applyRipple(View v, int rippleColor) {
        if (!(v.getBackground() instanceof GradientDrawable)) return;
        GradientDrawable mask = (GradientDrawable) v.getBackground().getConstantState().newDrawable().mutate();
        mask.setColor(0xFFFFFFFF);
        v.setForeground(new RippleDrawable(ColorStateList.valueOf(rippleColor), null, mask));
    }

    /** 常规按钮（高 44dp、圆角 12dp），高度由调用方通过 LayoutParams 指定。 */
    public static TextView button(Context c, String text, int style) {
        return buildButton(c, text, style, 14, 12, 16);
    }

    /** 小号胶囊按钮（高 32dp），用于编辑栏。 */
    public static TextView chip(Context c, String text, int style) {
        return buildButton(c, text, style, 13, 16, 16);
    }

    private static TextView buildButton(Context c, String text, int style, float textSp, float radiusDp, int padH) {
        TextView b = new TextView(c);
        b.setText(text);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setGravity(Gravity.CENTER);
        b.setClickable(true);
        b.setFocusable(true);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        int pad = dp(c, padH);
        b.setPadding(pad, 0, pad, 0);
        switch (style) {
            case PRIMARY:
                b.setBackground(shape(c, OverlayTheme.ACCENT, radiusDp, 0, 0));
                b.setTextColor(OverlayTheme.ACCENT_ON);
                applyRipple(b, 0x40FFFFFF);
                break;
            case DANGER:
                b.setBackground(shape(c, OverlayTheme.withAlpha(OverlayTheme.DANGER, 0.14f), radiusDp,
                        OverlayTheme.withAlpha(OverlayTheme.DANGER, 0.38f), 1));
                b.setTextColor(OverlayTheme.DANGER);
                applyRipple(b, OverlayTheme.withAlpha(OverlayTheme.DANGER, 0.24f));
                break;
            default:
                b.setBackground(shape(c, 0x12FFFFFF, radiusDp, 0x1FFFFFFF, 1));
                b.setTextColor(OverlayTheme.TEXT);
                applyRipple(b, 0x26FFFFFF);
        }
        return b;
    }

    public static TextView label(Context c, String text, float sizeSp, int color, boolean medium) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create(medium ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        t.setIncludeFontPadding(false);
        return t;
    }

    /** 统计条目：左侧名称 + 右侧数值。 */
    public static final class StatTile {
        public final LinearLayout root;
        public final TextView value;

        StatTile(LinearLayout root, TextView value) {
            this.root = root;
            this.value = value;
        }
    }

    public static StatTile statTile(Context c, String name) {
        LinearLayout tile = new LinearLayout(c);
        tile.setOrientation(LinearLayout.HORIZONTAL);
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setBackground(shape(c, 0x0DFFFFFF, 12, 0x14FFFFFF, 1));
        int padH = dp(c, 14);
        tile.setPadding(padH, 0, padH, 0);
        TextView nameView = label(c, name, 13, OverlayTheme.TEXT2, false);
        TextView valueView = label(c, "—", 15, OverlayTheme.TEXT, true);
        valueView.setGravity(Gravity.END);
        tile.addView(nameView, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        tile.addView(valueView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return new StatTile(tile, valueView);
    }
}
