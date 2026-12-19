package com.wanshuang.launcher;

import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 插件体检。
 *
 * 背景：启动游戏时崩在一段混淆代码里（栈形如 v50.b / bf4.n / me0.p），
 * 而我们自己的包里没有任何短名类 —— 底包类名、androidx、kotlinx 全是原样。
 * Zalith 2.8.2 的插件系统会在 :game 进程里用 PathClassLoader 加载
 * **其他已安装应用** 的 APK（渲染器 / 驱动 / 原生插件），那些 APK 才是混淆的，
 * 所以崩溃来自第三方插件，不是我们的代码。
 *
 * 这个类把手机上所有插件应用列出来，写进日志，方便一眼定位是哪个。
 */
final class PluginAudit {

    private PluginAudit() {}

    /** 启动时把插件清单、上次崩溃信息、底包日志尾部一次性写进日志 */
    static void logStartup() {
        try { Core.log(describe()); } catch (Throwable ignored) {}
        try {
            File crash = new File(new File(Shell.externalRoot(), "logs"), "launcher_crash.log");
            if (crash.isFile()) {
                long age = System.currentTimeMillis() - crash.lastModified();
                Core.log("上次崩溃报告: " + crash.getName()
                        + "（" + (age / 60000L) + " 分钟前，" + crash.length() + " 字节）");
                if (age < 30L * 60L * 1000L) {
                    String tail = zalithLogTail(40);
                    if (tail != null) Core.log(tail);
                }
            } else {
                Core.log("上次崩溃报告: 无");
            }
        } catch (Throwable ignored) {}
    }

    /** 列出所有已安装的 Zalith 插件应用 */
    static String describe() {
        StringBuilder sb = new StringBuilder();
        try {
            PackageManager pm = Core.ctx.getPackageManager();
            List<ResolveInfo> rs = pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN),
                    PackageManager.GET_META_DATA | PackageManager.GET_SHARED_LIBRARY_FILES);
            int n = 0;
            for (ResolveInfo r : rs) {
                ApplicationInfo ai = r.activityInfo == null ? null : r.activityInfo.applicationInfo;
                if (ai == null || ai.metaData == null) continue;
                Bundle md = ai.metaData;
                boolean driver = false, renderer = false, nativePlugin = false;
                boolean v2 = false;
                try { driver = md.getBoolean("fclPlugin", false); } catch (Throwable ignored) {}
                try { renderer = md.getBoolean("zalithRendererPlugin", false); } catch (Throwable ignored) {}
                try { nativePlugin = md.getBoolean("FCLNativePlugin", false); } catch (Throwable ignored) {}
                try {
                    String s = md.getString("fclPlugin_V2");
                    v2 = s != null || md.getInt("fclPlugin_V2", 0) != 0;
                } catch (Throwable ignored) {}
                if (!driver && !renderer && !nativePlugin && !v2) continue;

                n++;
                StringBuilder kind = new StringBuilder();
                if (driver) kind.append("driver ");
                if (renderer) kind.append("renderer ");
                if (v2) kind.append("rendererV2 ");
                if (nativePlugin) kind.append("native ");
                sb.append("\n  ").append(n).append(". ")
                        .append(ai.packageName)
                        .append(" | ").append(label(pm, ai))
                        .append(" | ").append(version(pm, ai.packageName))
                        .append(" | ").append(kind.toString().trim());
                // 插件声明的最低/最高 MC 版本，不匹配时最容易崩
                String min = metaString(md, "minMCVer");
                String max = metaString(md, "maxMCVer");
                if (min != null || max != null) {
                    sb.append(" | MC ").append(min == null ? "?" : min)
                            .append("~").append(max == null ? "?" : max);
                }
            }
            if (n == 0) return "插件体检: 没有检测到任何 Zalith 插件应用（游戏只用内置渲染器）";
            return "插件体检: 检测到 " + n + " 个插件应用" + sb;
        } catch (Throwable t) {
            return "插件体检失败: " + t;
        }
    }

    private static String metaString(Bundle md, String key) {
        try {
            Object v = md.get(key);
            return v == null ? null : String.valueOf(v);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String label(PackageManager pm, ApplicationInfo ai) {
        try {
            CharSequence c = pm.getApplicationLabel(ai);
            return c == null ? "?" : c.toString();
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String version(PackageManager pm, String pkg) {
        try {
            PackageInfo pi = pm.getPackageInfo(pkg, 0);
            return pi.versionName == null ? "?" : pi.versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    /**
     * 上次崩溃后，把底包自己的日志尾部也捞进我们的日志。
     * 插件导入失败时 Zalith 只往它自己的日志里写，不写我们的。
     */
    static String zalithLogTail(int maxLines) {
        try {
            File dir = new File(Shell.externalRoot(), "logs");
            File[] fs = dir.listFiles();
            if (fs == null) return null;
            File best = null;
            for (File f : fs) {
                String n = f.getName();
                if (!n.startsWith("log_") || !n.endsWith(".log")) continue;
                if (best == null || f.lastModified() > best.lastModified()) best = f;
            }
            if (best == null) return null;
            BufferedReader r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(best), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            try {
                String line;
                int total = 0;
                java.util.ArrayDeque<String> keep = new java.util.ArrayDeque<String>();
                while ((line = r.readLine()) != null) {
                    total++;
                    if (line.trim().isEmpty()) continue;
                    keep.addLast(line);
                    if (keep.size() > maxLines) keep.removeFirst();
                }
                sb.append("底包日志 ").append(best.getName()).append("（共 ").append(total)
                        .append(" 行，取末尾 ").append(keep.size()).append(" 行）");
                for (String l : keep) {
                    sb.append("\n  zl: ").append(l.length() > 220 ? l.substring(0, 220) : l);
                }
            } finally {
                r.close();
            }
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }
}
