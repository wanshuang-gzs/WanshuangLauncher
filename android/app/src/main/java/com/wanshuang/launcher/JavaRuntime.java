package com.wanshuang.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.List;

/**
 * Java 运行时（套壳版）：直接复用 ZalithLauncher2 APK 内置的
 * Internal-8 / Internal-17 / Internal-21 / Internal-25 四个 arm64 JRE。
 * 需要时由 Shell 从 assets/runtimes/jre-X 释放到内置 games/runtimes 目录。
 */
public final class JavaRuntime {

    static final String[] BUILTIN_MAJORS = {"8", "17", "21", "25"};
    static final String[] BUILTIN_NAMES = {"Internal-8", "Internal-17", "Internal-21", "Internal-25"};

    private JavaRuntime() {}

    interface Reporter { void report(int pct, String message); }

    /** 列出全部可用运行时：4 个内置（即使尚未解压也显示，避免前端误报缺 Java）+ 已导入的自定义运行时。 */
    static JSONArray detectAll() {
        JSONArray out = new JSONArray();
        List<String> seen = new ArrayList<>();
        for (int i = 0; i < BUILTIN_MAJORS.length; i++) {
            int major = Integer.parseInt(BUILTIN_MAJORS[i]);
            String path = Shell.runtimePath(BUILTIN_NAMES[i]);
            seen.add(path);
            try {
                JSONObject o = new JSONObject();
                o.put("path", path);
                o.put("major", major);
                o.put("version", String.valueOf(major));
                o.put("builtin", true);
                out.put(o);
            } catch (Exception ignored) {}
        }
        try {
            File[] dirs = Shell.runtimesDir().listFiles();
            if (dirs != null) {
                for (File d : dirs) {
                    if (!d.isDirectory()) continue;
                    if (d.getName().startsWith("Internal-")) continue;
                    File java = new File(d, "bin/java");
                    if (!java.isFile()) continue;
                    String path = java.getAbsolutePath();
                    if (seen.contains(path)) continue;
                    seen.add(path);
                    int major = majorFromReleaseOrName(java);
                    JSONObject o = new JSONObject();
                    o.put("path", path);
                    o.put("major", major);
                    o.put("version", major <= 0 ? "unknown" : String.valueOf(major));
                    out.put(o);
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /** 选取满足 requiredMajor 的运行时路径（内置优先，尚未解压也返回虚拟路径；启动时再释放）。 */
    static String detectBest(int requiredMajor) {
        return Shell.runtimePath(Shell.pickRuntimeName(requiredMajor));
    }

    static String probeMajor(String javaPath) {
        if (javaPath == null || javaPath.isEmpty()) return null;
        String name = Shell.runtimeNameFromPath(javaPath);
        if (name != null && name.startsWith("Internal-")) {
            return name.substring("Internal-".length());
        }
        try {
            // 先读 release 文件（不执行子进程），失败再尝试 java -version
            File java = new File(javaPath);
            File release = new File(java.getParentFile().getParentFile(), "release");
            if (release.isFile()) {
                String text = Versions.readText(release);
                Matcher m = Pattern
                        .compile("JAVA_VERSION=\"([0-9]+)(?:\\.([0-9]+))?").matcher(text);
                if (m.find()) {
                    int first = Integer.parseInt(m.group(1));
                    if (first == 1 && m.group(2) != null) return m.group(2);
                    return String.valueOf(first);
                }
            }
            ProcessBuilder pb = new ProcessBuilder(Shell.javaCommand(javaPath, "-version"));
            String ld = Shell.javaLdPath(javaPath);
            if (!ld.isEmpty()) pb.environment().put("LD_LIBRARY_PATH", ld);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder sb = new StringBuilder();
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()))) {
                String line;
                int guard = 0;
                while ((line = r.readLine()) != null && guard++ < 20) sb.append(line).append('\n');
            }
            p.waitFor();
            Matcher m = Pattern
                    .compile("version \"(\\d+)(?:\\.(\\d+))?\"").matcher(sb.toString());
            if (m.find()) {
                int first = Integer.parseInt(m.group(1));
                if (first == 1 && m.group(2) != null) return m.group(2);
                return String.valueOf(first);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static int majorFromReleaseOrName(File java) {
        try {
            File release = new File(java.getParentFile().getParentFile(), "release");
            if (release.isFile()) {
                String text = Versions.readText(release);
                Matcher m = Pattern
                        .compile("JAVA_VERSION=\"([0-9]+)").matcher(text);
                if (m.find()) return Integer.parseInt(m.group(1));
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    static int majorOf(String javaPath) {
        String m = probeMajor(javaPath);
        if (m == null) return 0;
        try { return Integer.parseInt(m); } catch (Throwable t) { return 0; }
    }

    /** 仅查询路径（不释放）。 */
    static String findFor(int requiredMajor) {
        return detectBest(requiredMajor);
    }

    /** 确保指定主版本的运行时就绪并返回 bin/java 路径（供加载器安装器等子进程使用）。 */
    static String ensureForMajor(int requiredMajor) throws Exception {
        String name = Shell.pickRuntimeName(requiredMajor);
        String path = Shell.ensureRuntimeByName(name, new Reporter() {
            public void report(int pct, String message) { Core.log(message); }
        });
        Core.put("javaPath", path);
        return path;
    }

    private static JSONObject successResult(String path, int major, boolean reused) {
        JSONObject r = new JSONObject();
        try {
            r.put("success", true);
            r.put("path", path);
            r.put("javaPath", path);
            r.put("major", major);
            r.put("reused", reused);
        } catch (Exception ignored) {}
        return r;
    }

    private static JSONObject errorResult(String msg) {
        JSONObject r = new JSONObject();
        try {
            r.put("success", false);
            r.put("error", msg == null ? "Java 运行时安装失败" : msg);
        } catch (Exception ignored) {}
        return r;
    }

    /** 一键「下载」：现在改为释放 APK 内置运行时，无需联网。 */
    static JSONObject install(int major, Reporter rp) {
        try {
            if (major <= 0) major = 17;
            String name = Shell.pickRuntimeName(major);
            File java = new File(Shell.runtimePath(name));
            boolean wasReady = java.isFile() && new File(java.getParentFile().getParentFile(), "release").isFile();
            String path = Shell.ensureRuntimeByName(name, rp);
            int actual = majorOf(path);
            if (actual <= 0) actual = Integer.parseInt(name.substring("Internal-".length()));
            Core.put("javaPath", path);
            return successResult(path, actual, wasReady);
        } catch (Throwable t) {
            return errorResult(t.getMessage());
        }
    }

    static JSONObject installFromAsset(String name, int major, Reporter rp) {
        // 旧接口：asset:jre21 → 内置 Internal-21
        if (name != null && name.startsWith("jre")) {
            try { major = Integer.parseInt(name.substring(3)); } catch (Throwable ignored) {}
        }
        return install(major, rp);
    }

    /** 从 URL 下载自定义 JRE 包并释放到 Zalith runtimes 目录（Custom-xxx）。 */
    static JSONObject installFromUrl(String url, int major, Reporter rp) {
        File archive = null;
        try {
            String name = url.substring(url.lastIndexOf('/') + 1);
            if (name.isEmpty()) name = "jre.tar.xz";
            archive = new File(Core.ctx.getCacheDir(), name);
            if (rp != null) rp.report(2, "正在下载 Java " + major + "...");
            boolean ok = Http.download(url, archive, (done, total) -> {
                if (total > 0 && rp != null) rp.report(2 + (int) (done * 70 / total), "正在下载 Java " + major + "...");
            }, 2);
            if (!ok) throw new Exception("下载失败，请检查网络");
            return importArchive(archive, rp);
        } catch (Throwable t) {
            return errorResult(t.getMessage());
        } finally {
            if (archive != null) archive.delete();
        }
    }

    /** 导入外部 JRE 压缩包：解到内置 games/runtimes/Custom-xxx（可执行目录）。 */
    static JSONObject importArchive(File archive, Reporter rp) {
        try {
            if (archive == null || !archive.isFile()) throw new Exception("找不到运行时压缩包");
            if (rp != null) rp.report(40, "正在解压运行时...");
            String name = "Custom-" + System.currentTimeMillis();
            File target = new File(Shell.runtimesDir(), name);
            target.mkdirs();
            try {
                XzTar.extract(archive, target);
            } catch (Exception e) {
                Shell.deleteTree(target);
                throw e;
            }
            File java = findJavaBinary(target);
            if (java == null) {
                Shell.deleteTree(target);
                throw new Exception("压缩包里没有 bin/java，可能不是安卓可用的 JRE");
            }
            Shell.postPrepare(target);
            java.setExecutable(true, false);
            File binDir = java.getParentFile();
            if (binDir != null) {
                File[] bins = binDir.listFiles();
                if (bins != null) for (File b : bins) b.setExecutable(true, false);
            }
            String path = java.getAbsolutePath();
            int major = majorOf(path);
            Core.put("javaPath", path);
            if (rp != null) rp.report(100, "Java " + (major > 0 ? major : "") + " 就绪");
            Core.log("自定义 Java 运行时导入完成: " + path);
            return successResult(path, major, false);
        } catch (Throwable t) {
            return errorResult(t.getMessage());
        }
    }

    static JSONObject importFromDownloads(int major, Reporter rp) {
        try {
            File dl = Core.ctx.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS);
            File[] files = dl == null ? null : dl.listFiles();
            if (files != null) {
                for (File f : files) {
                    String n = f.getName().toLowerCase();
                    if ((n.startsWith("jre") || n.startsWith("java")) &&
                            (n.endsWith(".tar.xz") || n.endsWith(".zip") || n.endsWith(".tar.gz"))) {
                        Core.log("发现本地 Java 包: " + f.getAbsolutePath());
                        return importArchive(f, rp);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return errorResult("应用专属 Download 目录里没有找到 JRE 压缩包（套壳版已内置 Java 8/17/21/25，一般无需手动导入）");
    }

    private static File findJavaBinary(File root) {
        File direct = new File(root, "bin/java");
        if (direct.isFile()) return direct;
        File[] kids = root.listFiles();
        if (kids == null) return null;
        for (File k : kids) {
            if (k.isDirectory()) {
                File f = findJavaBinary(k);
                if (f != null) return f;
            }
        }
        return null;
    }
}
