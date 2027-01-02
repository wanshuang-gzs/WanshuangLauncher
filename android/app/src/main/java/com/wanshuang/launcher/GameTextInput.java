package com.wanshuang.launcher;

import android.app.Activity;
import android.content.Context;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;

import com.wanshuang.runtime.InputSender;

/**
 * 游戏内文本输入：一个 1×1 的透明 EditText 承接系统输入法，把输入内容转成 GLFW 字符/按键事件发给游戏。
 * 按 T 打开聊天框时自动拉起软键盘；中文输入法通过 commitText 提交成最终文字，拼音候选阶段不会误发字母。
 */
public final class GameTextInput {

    /** 提交换行 / 删除时回调，由 GameActivity 决定是否顺带收起键盘。 */
    public interface Listener {
        void onEnterSent();
    }

    private final Activity activity;
    private final HiddenEditText edit;
    private Listener listener;
    private boolean showing = false;

    public GameTextInput(Activity activity, FrameLayout root) {
        this.activity = activity;
        this.edit = new HiddenEditText(activity);
        edit.setBackground(null);
        edit.setCursorVisible(false);
        edit.setFocusable(true);
        edit.setFocusableInTouchMode(true);
        edit.setLongClickable(false);
        edit.setAlpha(0f);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(2, 2);
        root.addView(edit, lp);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean isShowing() {
        return showing;
    }

    public void show() {
        showing = true;
        edit.setFocusableInTouchMode(true);
        edit.requestFocus();
        // 等一帧让焦点生效再拉输入法，部分机型立刻 showSoftInput 会失败
        edit.postDelayed(() -> {
            try {
                InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT);
            } catch (Throwable ignored) {}
        }, 60);
    }

    public void hide() {
        showing = false;
        try {
            InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(edit.getWindowToken(), 0);
        } catch (Throwable ignored) {}
        edit.clearFocus();
    }

    public void hideAndRefocusSurface(View surface) {
        hide();
        if (surface != null) surface.requestFocus();
    }

    private void sendText(CharSequence text) {
        if (text == null) return;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r') {
                boolean secondHalfOfCrLf = c == '\n' && i > 0 && text.charAt(i - 1) == '\r';
                if (!secondHalfOfCrLf) sendEnter();
            } else {
                InputSender.sendChar(c);
            }
        }
    }

    private void sendEnter() {
        InputSender.sendGlfwKey(257, true);
        InputSender.sendGlfwKey(257, false);
        if (listener != null) listener.onEnterSent();
    }

    private void sendBackspace() {
        InputSender.sendGlfwKey(259, true);
        InputSender.sendGlfwKey(259, false);
    }

    private static int glfwOfAndroidKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_ESCAPE: return 256;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return 257;
            case KeyEvent.KEYCODE_DEL: return 259;
            case KeyEvent.KEYCODE_FORWARD_DEL: return 261;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 263;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 262;
            case KeyEvent.KEYCODE_DPAD_UP: return 265;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 264;
            case KeyEvent.KEYCODE_TAB: return 258;
            case KeyEvent.KEYCODE_SHIFT_LEFT:
            case KeyEvent.KEYCODE_SHIFT_RIGHT: return 340;
            case KeyEvent.KEYCODE_CTRL_LEFT:
            case KeyEvent.KEYCODE_CTRL_RIGHT: return 341;
            case KeyEvent.KEYCODE_ALT_LEFT:
            case KeyEvent.KEYCODE_ALT_RIGHT: return 342;
            default: return -1;
        }
    }

    private final class HiddenEditText extends EditText {
        HiddenEditText(Context context) {
            super(context);
            setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        }

        @Override
        public boolean onCheckIsTextEditor() {
            return true;
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            InputConnection base = super.onCreateInputConnection(outAttrs);
            if (base == null) return null;
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_ENTER_ACTION
                    | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
            return new InputConnectionWrapper(base, true) {
                @Override
                public boolean commitText(CharSequence text, int newCursorPosition) {
                    sendText(text);
                    return true;
                }

                @Override
                public boolean setComposingText(CharSequence text, int newCursorPosition) {
                    // 拼音候选阶段不发送，等 commitText 提交最终文字
                    return true;
                }

                @Override
                public boolean finishComposingText() {
                    return true;
                }

                @Override
                public boolean setComposingRegion(int start, int end) {
                    return true;
                }

                @Override
                public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                    int count = beforeLength + afterLength;
                    for (int i = 0; i < count; i++) sendBackspace();
                    return true;
                }

                @Override
                public boolean sendKeyEvent(KeyEvent event) {
                    int kc = event.getKeyCode();
                    boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
                    if (kc == KeyEvent.KEYCODE_DEL) {
                        if (down) sendBackspace();
                        return true;
                    }
                    if (kc == KeyEvent.KEYCODE_ENTER || kc == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                        if (down && event.getRepeatCount() == 0) sendEnter();
                        return true;
                    }
                    int unicode = event.getUnicodeChar();
                    if (unicode >= 32 && kc != KeyEvent.KEYCODE_ESCAPE) {
                        if (down && event.getRepeatCount() == 0) InputSender.sendChar((char) unicode);
                        return true;
                    }
                    int glfw = glfwOfAndroidKey(kc);
                    if (glfw >= 0) {
                        InputSender.sendGlfwKey(glfw, down);
                    }
                    return true;
                }

                @Override
                public boolean performEditorAction(int editorAction) {
                    sendEnter();
                    return true;
                }
            };
        }
    }
}
