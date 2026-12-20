package com.wanshuang.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 模组加载器安装：Fabric / Quilt 用官方 profile json 直接生成版本；
 * Forge / NeoForge 下载官方 installer 并执行 `--installClient`（与 PC 版一致）。
 */
public final class Loaders {

    interface Reporter {
        void queue(String[] names, int done);
        void log(String msg);
    }

    private Loaders() {}

    static JSONObject install(JSONObject opts, Reporter rp) {
        JSONObject res = new JSONObject();
        try {
            String mc = opts.optString("mcVersion");
            String type = opts.optString("loaderType", "fabric");
            String loaderVersion = opts.optString("loaderVersion");
            String name = opts.optString("loaderName", type);
            if (mc.isEmpty()) throw new Exception("缺少游戏版本");

            // 先确保原版完整（依赖库/客户端/资源索引/原生库），否则加载器版本单独启动会缺库闪退
            if (!Versions.isBaseReady(mc)) {
                rp.log("正在补全原版 " + mc + " 的依赖库与资源（首次需要几分钟）...");
                JSONObject base = Versions.install(mc, (stage, msg, pct) -> rp.log(msg));
                if (!base.optBoolean("success")) {
                    throw new Exception("原版 " + mc + " 安装失败: " + base.optString("error", "未知错误"));
                }
            }

            String newId = mc + "-" + name.toLowerCase();
            File verDir = new File(Core.versionsDir(), newId);
            File existingJar = new File(verDir, newId + ".jar");
            if (Versions.metaFile(newId).exists()) {
                JSONObject existingMeta = Versions.readMeta(newId);
                boolean hasParentJar = false;
                if (existingMeta != null) {
                    String inh = existingMeta.optString("inheritsFrom", "");
                    if (!inh.isEmpty()) {
                        File parentJar = new File(new File(Core.versionsDir(), inh), inh + ".jar");
                        hasParentJar = parentJar.isFile();
                    }
                }
                if (existingJar.isFile() || hasParentJar) {
                    res.put("success", true);
                    res.put("alreadyInstalled", true);
                    res.put("newVersionId", newId);
                    return res;
                }
            }
            if (verDir.exists()) deleteRecursive(verDir);
            verDir.mkdirs();

            if ("fabric".equals(type) || "quilt".equals(type)) {
                installMetaLoader(mc, type, loaderVersion, newId, verDir, rp);
            } else {
                installByInstaller(mc, type, name, loaderVersion, newId, verDir, rp);
            }

            res.put("success", true);
            res.put("newVersionId", newId);
        } catch (Exception e) {
            Core.log("加载器安装失败: " + e.getMessage());
            try {
                res.put("success", false);
                res.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {}
        }
        return res;
    }

    // ── Fabric / Quilt ──
    private static void installMetaLoader(String mc, String type, String loaderVersion, String newId,
                                          File verDir, Reporter rp) throws Exception {
        rp.queue(new String[]{"获取配置文件", "原版客户端", "复制原版 jar", "下载依赖库", "完成"}, 0);
        String metaUrl = "fabric".equals(type)
                ? "https://meta.fabricmc.net/v2/versions/loader/" + mc + "/" + loaderVersion + "/profile/json"
                : "https://meta.quiltmc.org/v3/versions/loader/" + mc + "/" + loaderVersion + "/profile/json";
        rp.log("正在获取加载器配置: " + type + " " + loaderVersion);
        JSONObject profile = Http.getJsonLoader(metaUrl);
        profile.put("id", newId);
        Versions.writeText(Versions.metaFile(newId), profile.toString(2));
        rp.queue(new String[]{"获取配置文件", "原版客户端", "复制原版 jar", "下载依赖库", "完成"}, 1);

        File srcJar = new File(new File(Core.versionsDir(), mc), mc + ".jar");
        if (!srcJar.exists()) {
            JSONObject baseMeta = Versions.readMeta(mc);
            if (baseMeta == null) baseMeta = Versions.resolve(mc);
            JSONObject client = baseMeta.optJSONObject("downloads") == null ? null
                    : baseMeta.optJSONObject("downloads").optJSONObject("client");
            if (client == null || client.optString("url", "").isEmpty()) throw new Exception("无法获取原版客户端下载地址");
            rp.log("正在下载原版 " + mc + " 客户端...");
            if (!Http.download(client.optString("url"), srcJar)) throw new Exception("原版客户端下载失败");
        }
        rp.queue(new String[]{"获取配置文件", "原版客户端", "复制原版 jar", "下载依赖库", "完成"}, 2);

        File dstJar = new File(verDir, newId + ".jar");
        copy(srcJar, dstJar);
        rp.queue(new String[]{"获取配置文件", "原版客户端", "复制原版 jar", "下载依赖库", "完成"}, 3);

        JSONArray libs = profile.optJSONArray("libraries");
        int total = libs == null ? 0 : libs.length();
        for (int i = 0; i < total; i++) {
            JSONObject lib = libs.getJSONObject(i);
            File p = Versions.libraryPath(lib);
            if (p == null) continue;
            if (!p.exists()) {
                String url = Versions.libraryUrl(lib);
                if (url != null) Http.downloadLoader(url, p, null, 3, 30000);
            }
            if (i % 3 == 0) rp.log("加载器依赖 " + (i + 1) + "/" + total);
        }
        rp.queue(new String[]{"获取配置文件", "原版客户端", "复制原版 jar", "下载依赖库", "完成"}, 5);
    }

    // ── Forge / NeoForge ──
    private static void installByInstaller(String mc, String type, String name, String loaderVersion,
                                           String newId, File verDir, Reporter rp) throws Exception {
        String label = "neoforge".equals(type) ? "NeoForge" : "Forge";
        rp.queue(new String[]{"下载安装器", "运行安装器", "整理版本目录", "完成"}, 0);

        // 套壳版：加载器安装器使用 Zalith 内置运行时（需要时自动释放）
        int needMajor = Api.requiredMajor(mc);
        if (needMajor <= 0) {
            try {
                JSONObject mcMeta = Versions.readMeta(mc);
                JSONObject jv = mcMeta == null ? null : mcMeta.optJSONObject("javaVersion");
                if (jv != null && jv.optInt("majorVersion", 0) > 0) needMajor = jv.optInt("majorVersion");
            } catch (Throwable ignored) {}
        }
        if (needMajor <= 0) needMajor = 17;
        rp.log("正在准备 Java " + needMajor + " 运行时...");
        String javaPath;
        try {
            javaPath = JavaRuntime.ensureForMajor(needMajor);
        } catch (Throwable t) {
            throw new Exception("安装 " + label + " 需要 Java 运行时: " + t.getMessage());
        }
        File java = new File(javaPath);
        if (!Shell.ensureJavaExecutable(java)) {
            throw new Exception(label + " 安装器需要可执行的 Java，但 " + javaPath
                    + " 无法执行，请在「设置 → Java 运行时」里删除该运行时后重试");
        }

        // 安装器要求存在 launcher_profiles.json，否则直接退出
        File profiles = new File(Core.mcDir(), "launcher_profiles.json");
        if (!profiles.exists()) {
            Versions.writeText(profiles, "{\"profiles\":{},\"settings\":{\"language\":\"zh_cn\"},\"version\":3}");
            rp.log("已创建 launcher_profiles.json（安装器要求）");
        }

        javaPath = java.getAbsolutePath();
        String verShort = loaderVersion.startsWith(mc + "-") ? loaderVersion.substring(mc.length() + 1) : loaderVersion;
        String[] candidates = "neoforge".equals(type)
                ? new String[]{"neoforge-" + verShort, mc + "-neoforge-" + verShort}
                : new String[]{mc + "-forge-" + verShort};

        File installer = new File(new File(Core.mcDir(), "runtime"), "loader-installer.jar");
        installer.getParentFile().mkdirs();
        String downloadUrl = "neoforge".equals(type)
                ? "https://maven.neoforged.net/releases/net/neoforged/neoforge/" + loaderVersion + "/neoforge-" + loaderVersion + "-installer.jar"
                : "https://maven.minecraftforge.net/net/minecraftforge/forge/"
                + (loaderVersion.startsWith(mc + "-") ? loaderVersion : mc + "-" + loaderVersion)
                + "/forge-" + (loaderVersion.startsWith(mc + "-") ? loaderVersion : mc + "-" + loaderVersion) + "-installer.jar";

        rp.log("正在下载 " + label + " 安装器...");
        boolean ok = Http.downloadLoader(downloadUrl, installer, null, 3, 30000);
        if (!ok) throw new Exception(label + " 安装器下载失败，请切换下载源后重试");
        rp.queue(new String[]{"下载安装器", "运行安装器", "整理版本目录", "完成"}, 1);

        Set<String> before = listDirs(Core.versionsDir());
        rp.log("正在运行 " + label + " 安装器（可能需要 1~3 分钟）...");
        int code = runInstaller(java.getAbsolutePath(), installer, rp);

        String created = null;
        for (String d : listDirs(Core.versionsDir())) {
            if (!before.contains(d)) { created = d; break; }
        }
        if (created == null) {
            for (String c : candidates) {
                if (new File(Core.versionsDir(), c).exists()) { created = c; break; }
            }
        }
        if (created == null && code != 0) {
            throw new Exception(label + " 安装器运行失败（退出码 " + code + "），日志见上方输出");
        }
        if (created == null) throw new Exception(label + " 安装器执行完毕但没有生成版本目录");

        rp.log("安装器生成的版本: " + created);
        File tempDir = new File(Core.versionsDir(), created);
        if (!tempDir.equals(verDir)) {
            if (verDir.exists()) deleteRecursive(verDir);
            if (!tempDir.renameTo(verDir)) throw new Exception("整理版本目录失败");
        }
        // 安装器生成的 json / jar 名字不是我们的 id，需要改名
        File[] files = verDir.listFiles();
        if (files != null) {
            for (File f : files) {
                String n = f.getName();
                if (n.endsWith(".json") && !n.equals(newId + ".json")) {
                    JSONObject data = new JSONObject(Versions.readText(f));
                    data.put("id", newId);
                    Versions.writeText(new File(verDir, newId + ".json"), data.toString(2));
                    f.delete();
                } else if (n.endsWith(".jar") && !n.equals(newId + ".jar")) {
                    f.renameTo(new File(verDir, newId + ".jar"));
                }
            }
        }
        installer.delete();
        rp.queue(new String[]{"下载安装器", "运行安装器", "整理版本目录", "完成"}, 4);
    }

    /**
     * 跑加载器安装器。
     *
     * 首选底包 :jvm 进程的进程内 JVM（无 exec，Android 10+ 唯一能跑通的路径）；
     * 服务起不来时才回退到老的子进程方式（Android 9 及以下、或服务被系统拦的情况）。
     */
    private static int runInstaller(String javaPath, File installer, final Reporter rp) {
        String check = jarCheck(installer);
        if (check == null) {
            rp.log("安装器 jar 校验失败：不是有效的 jar 文件（可能下载损坏），请重新导入");
            return -1;
        }
        rp.log("安装器: " + check);
        // 官方安装器不指定 --mirror 时会从 maven.minecraftforge.net 串行下载，国内经常卡死/失败
        String mirror = Http.forgeMavenMirror();
        if (!mirror.isEmpty()) rp.log("安装器镜像源: " + mirror);
        rp.log("正在用独立内核进程运行安装器（Java 17，已关闭渲染层）...");
        int code = WslJvm.run(javaPath, installer, Core.mcDir(), mirror, new WslJvm.Log() {
            public void log(String msg) { rp.log(msg); }
        }, 15L * 60L * 1000L);
        if (code == WslJvm.ERR_NOT_STARTED) {
            rp.log("独立 JVM 宿主不可用，回退到内核 :jvm 服务");
            String cache = Core.ctx.getCacheDir().getAbsolutePath();
            String args = "-Djava.io.tmpdir=\"" + cache + "\""
                    + " -Dfile.encoding=UTF-8 -Duser.language=en -Duser.country=US"
                    + " -jar \"" + installer.getAbsolutePath() + "\""
                    + " --installClient \"" + Core.mcDir().getAbsolutePath() + "\""
                    + (mirror.isEmpty() ? "" : " --mirror \"" + mirror + "\"");
            code = InstallerJvm.run(javaPath, args, new InstallerJvm.Log() {
                public void log(String msg) { rp.log(msg); }
            }, 15L * 60L * 1000L);
            if (code == InstallerJvm.ERR_NOT_STARTED) {
                rp.log("内核 JVM 服务也不可用，回退到系统子进程方式");
                return runInstallerExec(javaPath, installer, rp);
            }
            if (code == InstallerJvm.ERR_TIMEOUT) return -4;
            if (code == InstallerJvm.ERR_NO_CODE) return 0;
            return code;
        }
        if (code == WslJvm.ERR_TIMEOUT) return -4;
        if (code == WslJvm.ERR_NO_CODE) return 0;
        return code;
    }

    /** 装之前先确认 jar 本身是好的（多线程下载若有空洞，这里能立刻发现） */
    private static String jarCheck(File jar) {
        if (jar == null || !jar.isFile() || jar.length() < 1024L) return null;
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar)) {
            java.util.zip.ZipEntry e = zf.getEntry("META-INF/MANIFEST.MF");
            if (e == null) return null;
            String main = null;
            try (java.io.InputStream in = zf.getInputStream(e)) {
                java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.regionMatches(true, 0, "Main-Class:", 0, 11)) {
                        main = line.substring(11).trim();
                        break;
                    }
                }
            }
            if (main == null || main.isEmpty()) return null;
            return (jar.length() / 1024L) + " KB, Main-Class=" + main + ", entries=" + zf.size();
        } catch (Throwable t) {
            return null;
        }
    }

    private static int runInstallerExec(String javaPath, File installer, Reporter rp) {
        try {
            String mirror = Http.forgeMavenMirror();
            List<String> argList = new java.util.ArrayList<String>();
            argList.add("-Djava.io.tmpdir=" + Core.ctx.getCacheDir().getAbsolutePath());
            argList.add("-jar");
            argList.add(installer.getAbsolutePath());
            argList.add("--installClient");
            argList.add(Core.mcDir().getAbsolutePath());
            if (!mirror.isEmpty()) {
                argList.add("--mirror");
                argList.add(mirror);
            }
            String[] args = argList.toArray(new String[0]);
            List<String> cmd = Shell.javaCommand(javaPath, args);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(Core.mcDir());
            pb.redirectErrorStream(true);
            try {
                String ld = Shell.javaLdPath(javaPath);
                String oldLd = pb.environment().get("LD_LIBRARY_PATH");
                pb.environment().put("LD_LIBRARY_PATH", oldLd == null || oldLd.isEmpty() ? ld : (ld + ":" + oldLd));
            } catch (Throwable ignored) {}
            File cacheDir = Core.ctx.getCacheDir();
            pb.environment().put("TMPDIR", cacheDir.getAbsolutePath());
            Process p;
            try {
                p = pb.start();
            } catch (java.io.IOException ioe) {
                String msg = String.valueOf(ioe.getMessage());
                if (!msg.contains("error=13") && !msg.contains("Permission denied")) throw ioe;
                // Android 10+ 不允许直接 exec data 目录里的二进制，换系统 linker 加载
                List<String> alt = Shell.javaCommandViaLinker(javaPath, args);
                if (alt == null) throw ioe;
                rp.log("直接启动 Java 被系统拦截（error=13），改用系统 linker 加载");
                ProcessBuilder pb2 = new ProcessBuilder(alt);
                pb2.directory(Core.mcDir());
                pb2.redirectErrorStream(true);
                try {
                    String ld = Shell.javaLdPath(javaPath);
                    String oldLd = pb2.environment().get("LD_LIBRARY_PATH");
                    pb2.environment().put("LD_LIBRARY_PATH", oldLd == null || oldLd.isEmpty() ? ld : (ld + ":" + oldLd));
                } catch (Throwable ignored) {}
                pb2.environment().put("TMPDIR", Core.ctx.getCacheDir().getAbsolutePath());
                p = pb2.start();
            }
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                int guard = 0;
                while ((line = r.readLine()) != null && guard++ < 4000) {
                    if (!line.trim().isEmpty()) rp.log(line.length() > 200 ? line.substring(0, 200) : line);
                }
            }
            return p.waitFor();
        } catch (Exception e) {
            rp.log("安装器执行异常: " + e.getMessage());
            return -1;
        }
    }

    private static Set<String> listDirs(File dir) {
        Set<String> out = new HashSet<>();
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) if (f.isDirectory()) out.add(f.getName());
        return out;
    }

    private static void copy(File src, File dst) throws Exception {
        try (InputStream in = new java.io.FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static void deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        f.delete();
    }
}