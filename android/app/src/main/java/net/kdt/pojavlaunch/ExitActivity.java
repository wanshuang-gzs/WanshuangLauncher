package net.kdt.pojavlaunch;

import android.content.Context;
import android.util.Log;
import android.widget.Toast;

/**
 * 运行层要求存在的退出回调类（native 通过 FindClass 查找）。
 * 游戏非 0 退出时会被调用；这里只做提示与日志，不弹系统对话框。
 */
public final class ExitActivity {
    private ExitActivity() {}

    public static void showExitMessage(Context context, int code, boolean isSignal) {
        Log.e("WanshuangRuntime", "JVM exited, code=" + code + ", signal=" + isSignal);
        try {
            if (context != null) {
                Toast.makeText(context, "游戏进程已退出 (code=" + code + ")", Toast.LENGTH_LONG).show();
            }
        } catch (Throwable ignored) {
        }
    }
}
