package com.wanshuang.launcher.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import com.wanshuang.runtime.OverlayTheme;

/**
 * 游戏内悬浮界面的通用构件工厂：统一圆角、字号、配色和按压反馈。
 * 全部用代码构建，不依赖 XML，方便在 :game 进程里直接用；颜色全部取自 OverlayTheme，
 * 因此启动器换主题时这里会一起变。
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

    /** 小号胶囊按钮（高 32dp），用于编辑栏、列表里的操作。 */
    public static TextView chip(Context c, String text, int style) {
        return buildButton(c, text, style, 13, 16, 14);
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
                applyRipple(b, OverlayTheme.withAlpha(OverlayTheme.ACCENT_ON, 0.22f));
                break;
            case DANGER:
                b.setBackground(shape(c, OverlayTheme.withAlpha(OverlayTheme.DANGER, 0.14f), radiusDp,
                        OverlayTheme.withAlpha(OverlayTheme.DANGER, 0.38f), 1));
                b.setTextColor(OverlayTheme.DANGER);
                applyRipple(b, OverlayTheme.withAlpha(OverlayTheme.DANGER, 0.24f));
                break;
            default:
                b.setBackground(shape(c, OverlayTheme.CONTROL, radiusDp, OverlayTheme.CONTROL_BORDER, 1));
                b.setTextColor(OverlayTheme.TEXT);
                applyRipple(b, OverlayTheme.CONTROL_RIPPLE);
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

    /** 单行输入框（房间码、自定义键码），配色跟随主题。 */
    public static EditText input(Context c, String hint) {
        EditText e = new EditText(c);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        e.setTextColor(OverlayTheme.TEXT);
        e.setHintTextColor(OverlayTheme.TEXT3);
        e.setBackground(shape(c, OverlayTheme.TILE, 12, OverlayTheme.TILE_BORDER, 1));
        e.setPadding(dp(c, 14), 0, dp(c, 14), 0);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        e.setIncludeFontPadding(false);
        return e;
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
        tile.setBackground(shape(c, OverlayTheme.TILE, 12, OverlayTheme.TILE_BORDER, 1));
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

    /** 「名称 …… 控件」一行，右侧放开关。 */
    public static LinearLayout switchRow(Context c, String name, ToggleView toggle) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = label(c, name, 14, OverlayTheme.TEXT, false);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(label, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(toggle, new LinearLayout.LayoutParams(dp(c, 44), dp(c, 24)));
        return row;
    }

    /** 分组卡片：圆角浅底 + 小标题，返回纵向内容容器，设置项按组放进去更整齐。 */
    public static LinearLayout groupCard(Context c, String title) {
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(shape(c, OverlayTheme.TILE, 16, OverlayTheme.TILE_BORDER, 1));
        int padH = dp(c, 14);
        card.setPadding(padH, dp(c, 10), padH, dp(c, 8));
        if (title != null && !title.isEmpty()) {
            TextView t = label(c, title, 12, OverlayTheme.TEXT3, true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(c, 2);
            card.addView(t, lp);
        }
        return card;
    }

    /** 数值回调（避免依赖 java.util.function 在低版本上的兼容问题）。 */
    public interface IntAction {
        void run(int value);
    }

    /** 滑条设置项：名称 + 当前值 + SeekBar。 */
    public static final class SliderRow {
        public final LinearLayout root;
        public final SeekBar bar;
        public final TextView value;

        SliderRow(LinearLayout root, SeekBar bar, TextView value) {
            this.root = root;
            this.bar = bar;
            this.value = value;
        }
    }

    public static SliderRow sliderRow(Context c, String name, int min, int max, int step,
                                      int current, String suffix, IntAction onChange, IntAction onCommit) {
        if (step <= 0) step = 1;
        final int fMin = min;
        final int fStep = step;
        LinearLayout root = new LinearLayout(c);
        root.setOrientation(LinearLayout.VERTICAL);
        LinearLayout top = new LinearLayout(c);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView nameView = label(c, name, 14, OverlayTheme.TEXT, false);
        nameView.setSingleLine(true);
        final TextView valueView = label(c, current + suffix, 13, OverlayTheme.TEXT2, true);
        top.addView(nameView, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        top.addView(valueView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(top, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(c, 22)));

        SeekBar bar = new SeekBar(c);
        bar.setMax(Math.max(1, (max - min) / step));
        bar.setProgress(Math.max(0, Math.min(bar.getMax(), (current - min) / step)));
        bar.setProgressTintList(ColorStateList.valueOf(OverlayTheme.ACCENT));
        bar.setThumbTintList(ColorStateList.valueOf(OverlayTheme.ACCENT));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(OverlayTheme.TILE_BORDER));
        bar.setPadding(0, 0, 0, 0);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int v = fMin + progress * fStep;
                valueView.setText(v + suffix);
                if (fromUser && onChange != null) onChange.run(v);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (onCommit != null) onCommit.run(fMin + seekBar.getProgress() * fStep);
            }
        });
        root.addView(bar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(c, 30)));
        return new SliderRow(root, bar, valueView);
    }

    /** 设置项之间的分隔线。 */
    public static View divider(Context c) {
        View v = new View(c);
        v.setBackgroundColor(OverlayTheme.DIVIDER);
        return v;
    }
}
