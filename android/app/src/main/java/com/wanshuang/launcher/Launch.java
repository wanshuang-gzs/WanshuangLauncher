package com.wanshuang.launcher;

import org.json.JSONObject;

/**
 * 启动入口：保留原有前端调用约定（cfg 字段不变）。
 * 实际启动由自研内核（Shell → LaunchRequest → GameActivity :game 进程）完成。
 */
public final class Launch {

    /** 游戏退出广播，GameActivity 退出时发送，MainActivity 注册接收后恢复按钮状态。 */
    public static final String ACTION_GAME_EXITED = GameActivity.ACTION_GAME_EXITED;

    private static volatile boolean launching = false;
    private static volatile boolean running = false;

    private Launch() {}

    /** 游戏是否在运行（拉起 :game 后为 true，收到 GAME_EXITED 广播后为 false）。 */
    static boolean isRunning() {
        return running;
    }

    /** Shell.launch 成功拉起 GameActivity 后调用。 */
    static void markRunning() {
        running = true;
    }

    /** GameActivity 退出（或收到退出广播）时回调。 */
    static void onGameExit(int code, boolean crashed) {
        running = false;
        try {
            Core.log(crashed
                    ? "游戏异常退出（退出码 " + code + "），可在日志面板查看详情"
                    : "游戏进程已结束（退出码 " + code + "）");
        } catch (Throwable ignored) {}
    }

    static void kill() {
        // 游戏运行在独立 :game 进程的 GameActivity 中，主界面进程不需要也不应该杀它；
        // 用户在游戏内点「结束游戏」即可退出。
    }

    /**
     * 在交给启动内核之前拦截残缺实例。
     * 这类问题继续启动只会在底层拼 classpath / 补库时以混淆堆栈崩溃，用户无法判断原因。
     */
    private static void validateLaunchable(String versionId, JSONObject rawMeta, JSONObject meta) throws Exception {
        if (rawMeta == null) throw new Exception("版本清单损坏或不可读，请重新安装: " + versionId);
        if (meta == null || meta.optString("mainClass", "").trim().isEmpty()) {
            throw new Exception("版本清单缺少 mainClass，请重新安装版本或导入整合包");
        }
        java.io.File versionDir = new java.io.File(Core.versionsDir(), versionId);
        // 旧版本写入的 wsl-pack-failed.json 不再作为阻断条件：个别模组拿不到下载源时
        // 只记录在 wsl-pack-missing.json 中，实例仍应允许正常启动。
        java.io.File failedMark = new java.io.File(versionDir, "wsl-pack-failed.json");
        if (failedMark.isFile()) failedMark.delete();

        String current = versionId;
        JSONObject currentMeta = rawMeta;
        java.util.HashSet<String> visited = new java.util.HashSet<>();
        while (currentMeta != null) {
            if (!visited.add(current)) throw new Exception("版本继承关系存在循环: " + current);
            java.io.File jar = new java.io.File(new java.io.File(Core.versionsDir(), current), current + ".jar");
            if (jar.isFile() && jar.length() > 0) break;
            String parent = currentMeta.optString("inheritsFrom", "");
            if (parent.isEmpty()) throw new Exception("缺少客户端 jar（" + current + "），请重新安装该版本");
            current = parent;
            currentMeta = Versions.readMeta(current);
            if (currentMeta == null) throw new Exception("缺少父版本清单（" + current + "），请重新导入整合包");
        }

        org.json.JSONArray libraries = meta.optJSONArray("libraries");
        java.util.ArrayList<String> missing = new java.util.ArrayList<>();
        if (libraries != null) {
            for (int i = 0; i < libraries.length(); i++) {
                JSONObject lib = libraries.optJSONObject(i);
                if (lib == null || !LaunchArguments.rulesAllowed(lib.optJSONArray("rules"))
                        || Versions.isNative(lib)) continue;
                String name = lib.optString("name", "");
                if (name.startsWith("org.lwjgl")) continue; // 运行层自带适配 Android 的 LWJGL
                java.io.File path = Versions.libraryPath(lib);
                if (path != null && (!path.isFile() || path.length() == 0)) {
                    missing.add(lib.optString("name", path.getName()));
                }
            }
        }
        if (!missing.isEmpty()) {
            StringBuilder examples = new StringBuilder();
            for (int i = 0; i < Math.min(3, missing.size()); i++) {
                if (i > 0) examples.append("、");
                examples.append(missing.get(i));
            }
            throw new Exception("缺少 " + missing.size() + " 个运行库（" + examples + (missing.size() > 3 ? "…" : "") +
                    "）。请重新安装版本或重试导入整合包；已阻止进入游戏后崩溃。");
        }
    }

    static JSONObject start(JSONObject cfg) {
        JSONObject res = new JSONObject();
        try {
            String versionId = cfg.optString("version");
            if (versionId == null || versionId.isEmpty()) throw new Exception("未选择版本");
            synchronized (Launch.class) {
                if (launching) throw new Exception("游戏正在启动中，请稍候");
                launching = true;
            }
            try {
                // 已导入的旧实例在启动前也应用一次 TIL 兼容补丁（幂等，无 TIL 则直接跳过）
                TilPatch.applyToInstance(new java.io.File(Core.versionsDir(), versionId));
                JSONObject rawMeta = Versions.readMeta(versionId);
                JSONObject meta = Versions.resolve(versionId);
                validateLaunchable(versionId, rawMeta, meta);
                int requiredMajor = 0;
                JSONObject jv = meta.optJSONObject("javaVersion");
                if (jv != null) requiredMajor = jv.optInt("majorVersion", 0);
                if (requiredMajor <= 0) requiredMajor = Api.requiredMajor(versionId);
                if (requiredMajor <= 0) requiredMajor = 8;
                String mcVersion = Shell.minecraftVersionOf(versionId, rawMeta != null ? rawMeta : meta);
                return Shell.launch(cfg, meta, requiredMajor, mcVersion);
            } finally {
                launching = false;
            }
        } catch (Throwable t) {
            try {
                res.put("success", false);
                res.put("error", t.getMessage() == null ? t.toString() : t.getMessage());
            } catch (Exception ignored) {}
            return res;
        }
    }
}
