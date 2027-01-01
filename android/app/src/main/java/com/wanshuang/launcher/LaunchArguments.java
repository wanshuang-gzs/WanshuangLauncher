package com.wanshuang.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 构造 Minecraft 客户端参数（1.13+ arguments.game/jvm，兼容旧版 minecraftArguments）。 */
public final class LaunchArguments {

    private static final Pattern SUB = Pattern.compile("\\$\\{(\\w+)\\}");

    private LaunchArguments() {}

    /** 组装后的启动参数：jvmArgs 放在 -cp 之前，gameArgs 放在主类之后。 */
    public static final class LaunchArgs {
        public final List<String> jvmArgs;
        public final List<String> gameArgs;

        LaunchArgs(List<String> jvmArgs, List<String> gameArgs) {
            this.jvmArgs = jvmArgs;
            this.gameArgs = gameArgs;
        }
    }

    public static LaunchArgs build(JSONObject versionJson, String id, String assetsIndex, String type,
                                   File gameDir, File assetsDir, File librariesDir, String nativesDir,
                                   List<File> classpath, String username, String uuid,
                                   String accessToken, String userType) {
        Map<String, String> subs = new HashMap<>();
        subs.put("auth_player_name", username);
        subs.put("auth_uuid", uuid);
        subs.put("auth_access_token", accessToken);
        subs.put("auth_session", accessToken);
        subs.put("auth_xuid", "");
        subs.put("clientid", "");
        subs.put("user_type", userType == null ? "legacy" : userType);
        subs.put("assets_root", assetsDir.getAbsolutePath());
        subs.put("game_assets", assetsDir.getAbsolutePath());
        subs.put("assets_index_name", assetsIndex == null ? "" : assetsIndex);
        subs.put("game_directory", gameDir.getAbsolutePath());
        subs.put("version_name", id == null ? "" : id);
        subs.put("version_type", type == null ? "" : type);
        subs.put("user_properties", "{}");
        subs.put("natives_directory", nativesDir == null ? "" : nativesDir);
        subs.put("library_directory", librariesDir.getAbsolutePath());
        subs.put("classpath_separator", ":");
        StringBuilder cp = new StringBuilder();
        if (classpath != null) {
            for (File f : classpath) {
                if (cp.length() > 0) cp.append(':');
                cp.append(f.getAbsolutePath());
            }
        }
        subs.put("classpath", cp.toString());
        subs.put("launcher_name", "wanshuang");
        subs.put("launcher_version", "3.0.0");

        JSONObject argsNode = versionJson.optJSONObject("arguments");
        List<String> rawGame = new ArrayList<>();
        JSONArray gameNode = argsNode == null ? null : argsNode.optJSONArray("game");
        if (gameNode != null) {
            rawGame.addAll(resolveArgs(gameNode, subs));
        } else {
            String legacy = versionJson.optString("minecraftArguments", "");
            for (String part : legacy.split(" ")) {
                if (!part.trim().isEmpty()) rawGame.add(substitute(part, subs));
            }
        }

        // 过滤 quickPlay 系列参数（需要时由启动流程按服务器地址单独追加）
        List<String> gameArgs = new ArrayList<>();
        int i = 0;
        while (i < rawGame.size()) {
            String arg = rawGame.get(i);
            if (arg.startsWith("--quickPlay")) {
                if ("--quickPlayMultiplayer".equals(arg) || "--quickPlayRealms".equals(arg)
                        || "--quickPlaySingleplayer".equals(arg)) {
                    i++; // 同时跳过其值
                }
                i++;
                continue;
            }
            gameArgs.add(arg);
            i++;
        }

        // 旧版 Forge 若缺少 --launchTarget，会触发 ImmediateWindowHandler 空指针
        int ltIndex = -1;
        for (int k = 0; k < gameArgs.size(); k++) {
            String a = gameArgs.get(k);
            if ("forgeclient".equals(a) || "forge_client".equals(a)) { ltIndex = k; break; }
        }
        if (ltIndex >= 0 && !gameArgs.contains("--launchTarget")) {
            gameArgs.add(ltIndex, "--launchTarget");
        }

        List<String> jvmArgs = new ArrayList<>();
        JSONArray jvmNode = argsNode == null ? null : argsNode.optJSONArray("jvm");
        if (jvmNode != null) {
            List<String> resolved = resolveArgs(jvmNode, subs);
            boolean skipNext = false;
            for (String arg : resolved) {
                if (skipNext) {
                    skipNext = false;
                    continue;
                }
                if ("-cp".equals(arg) || "-classpath".equals(arg) || "--class-path".equals(arg)) {
                    skipNext = true;
                    continue;
                }
                // 由 GameLauncher 统一设置的参数，避免重复
                if (arg.startsWith("-Djava.library.path=")
                        || arg.startsWith("-Dminecraft.launcher.brand=")
                        || arg.startsWith("-Dminecraft.launcher.version=")) continue;
                jvmArgs.add(arg);
            }
        }
        return new LaunchArgs(jvmArgs, gameArgs);
    }

    private static List<String> resolveArgs(JSONArray node, Map<String, String> subs) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < node.length(); i++) {
            Object element = node.opt(i);
            if (element instanceof String) {
                out.add((String) element);
            } else if (element instanceof JSONObject) {
                JSONObject obj = (JSONObject) element;
                if (!rulesAllowed(obj.optJSONArray("rules"))) continue;
                Object value = obj.opt("value");
                if (value instanceof String) {
                    out.add((String) value);
                } else if (value instanceof JSONArray) {
                    JSONArray arr = (JSONArray) value;
                    for (int k = 0; k < arr.length(); k++) {
                        Object v = arr.opt(k);
                        if (v instanceof String) out.add((String) v);
                    }
                }
            }
        }
        List<String> replaced = new ArrayList<>(out.size());
        for (String arg : out) replaced.add(substitute(arg, subs));
        return replaced;
    }

    private static String substitute(String arg, Map<String, String> subs) {
        Matcher m = SUB.matcher(arg);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String rep = subs.get(m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(rep == null ? "" : rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 按 Mojang 规则判断库/参数是否适用于 Android（视为 Linux；带 features 的规则一律不匹配）。 */
    public static boolean rulesAllowed(JSONArray rules) {
        if (rules == null || rules.length() == 0) return true;
        boolean allowed = false;
        for (int i = 0; i < rules.length(); i++) {
            JSONObject rule = rules.optJSONObject(i);
            if (rule == null) continue;
            String action = rule.optString("action", "");
            JSONObject os = rule.optJSONObject("os");
            JSONObject features = rule.optJSONObject("features");
            boolean matches = true;
            if (os != null) {
                String name = os.optString("name", "");
                if (!name.isEmpty() && !"linux".equals(name)) matches = false;
            }
            if (features != null) matches = false;
            if (matches) allowed = "allow".equals(action);
        }
        return allowed;
    }
}
