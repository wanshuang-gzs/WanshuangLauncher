package com.wanshuang.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;

/**
 * 更新检查与安装包安装。
 *
 * 安卓版只对齐安卓版本线：仅在 GitHub Releases 里挑选 tag 形如
 * `v1.3.3-android.24` 的发布，且必须带 APK 资产；PC 版发布（如 `v1.3.3`）
 * 一律忽略，避免「PC 发了新版 → 手机提示更新却装不了」。
 */
public final class Updater {

    private static final String DEFAULT_REPO = "wanshuang-gzs/WanshuangLauncher";
    /** 安卓版本线：1.3.3-android.24 / v1.3.3-android.24 */
    private static final java.util.regex.Pattern ANDROID_TAG =
            java.util.regex.Pattern.compile("^\\d+(?:\\.\\d+)*-android\\.\\d+$");

    private Updater() {}

    static JSONObject check() {
        JSONObject res = new JSONObject();
        try {
            String repo = Core.get("updateRepo", DEFAULT_REPO);
            String current = stripV(Core.VERSION_NAME);

            JSONArray rels = fetchReleases(repo);
            if (rels != null) {
                JSONObject best = null;
                for (int i = 0; i < rels.length(); i++) {
                    JSONObject rel = rels.optJSONObject(i);
                    if (rel == null) continue;
                    String tag = stripV(rel.optString("tag_name", ""));
                    if (!ANDROID_TAG.matcher(tag).matches()) continue;
                    if (best == null || isNewerVersion(tag, stripV(best.optString("tag_name", "")))) best = rel;
                }
                if (best == null) {
                    res.put("success", true);
                    res.put("current", current);
                    res.put("latest", current);
                    res.put("hasUpdate", false);
                    res.put("channel", "android");
                    res.put("assets", new JSONArray());
                    res.put("releaseUrl", "https://github.com/" + repo + "/releases");
                    res.put("url", "https://github.com/" + repo + "/releases");
                    res.put("note", "仓库里还没有安卓版本发布");
                    return res;
                }

                String latest = stripV(best.optString("tag_name", ""));
                String apkUrl = null;
                String apkName = null;
                long apkSize = 0;
                JSONArray assets = best.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.optJSONObject(i);
                        if (a == null) continue;
                        String name = a.optString("name", "");
                        if (name.toLowerCase().endsWith(".apk")) {
                            apkUrl = a.optString("browser_download_url");
                            apkName = name;
                            apkSize = a.optLong("size");
                            break;
                        }
                    }
                }

                String releaseUrl = best.optString("html_url", "");
                if (releaseUrl == null || releaseUrl.isEmpty()) {
                    releaseUrl = "https://github.com/" + repo + "/releases/tag/" + best.optString("tag_name", latest);
                }
                boolean newer = isNewerVersion(latest, current);
                res.put("success", true);
                res.put("current", current);
                res.put("latest", latest);
                res.put("channel", "android");
                res.put("hasUpdate", newer && apkUrl != null);
                res.put("name", best.optString("name", latest));
                res.put("notes", best.optString("body", ""));
                res.put("url", apkUrl != null ? apkUrl : releaseUrl);
                res.put("releaseUrl", releaseUrl);
                res.put("published", best.optString("published_at", ""));
                JSONArray out = new JSONArray();
                if (apkUrl != null) {
                    JSONObject a = new JSONObject();
                    a.put("name", apkName);
                    a.put("size", apkSize);
                    a.put("url", apkUrl);
                    out.put(a);
                }
                res.put("assets", out);
                if (newer && apkUrl == null) {
                    res.put("note", "新安卓版本没有附带 APK，请到发布页下载");
                }
                return res;
            }

            // GitHub API 不可用（限流/被墙）：退一步用 /releases/latest 的 302 拿 tag，且必须仍是安卓版本线
            String tag = latestTagViaRedirect(repo);
            if (tag != null) {
                String t = stripV(tag);
                boolean isAndroid = ANDROID_TAG.matcher(t).matches();
                boolean newer = isAndroid && isNewerVersion(t, current);
                res.put("success", true);
                res.put("current", current);
                res.put("latest", isAndroid ? t : current);
                res.put("channel", "android");
                res.put("hasUpdate", newer);
                res.put("name", tag);
                res.put("notes", "");
                String fallbackUrl = isAndroid
                        ? "https://github.com/" + repo + "/releases/tag/" + tag
                        : "https://github.com/" + repo + "/releases";
                res.put("url", fallbackUrl);
                res.put("releaseUrl", fallbackUrl);
                res.put("published", "");
                res.put("assets", new JSONArray());
                res.put("note", isAndroid
                        ? "GitHub API 不可用，已通过发布页获取安卓版本号；点击可到浏览器下载"
                        : "GitHub API 不可用；最新发布不是安卓版本，本次不提示更新");
                return res;
            }

            res.put("success", false);
            res.put("error", "无法连接 GitHub 发布页，请检查网络后重试");
        } catch (Exception e) {
            try {
                res.put("success", false);
                res.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {}
        }
        return res;
    }

    /** 取最近 30 条发布；失败返回 null 交给上层走发布页兜底。 */
    private static JSONArray fetchReleases(String repo) {
        try {
            java.net.HttpURLConnection c = Http.open(
                    "https://api.github.com/repos/" + repo + "/releases?per_page=30", 15000);
            c.setRequestProperty("Accept", "application/vnd.github+json");
            int code = c.getResponseCode();
            String text = Http.readAll(code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream());
            c.disconnect();
            if (code != 200 || text == null || text.isEmpty()) return null;
            return new JSONArray(text);
        } catch (Exception e) {
            return null;
        }
    }

    /** 下载 APK 并拉起系统安装器。 */
    static JSONObject downloadAndInstall(String url, String name) {
        return downloadAndInstall(url, name, 0L);
    }

    static JSONObject downloadAndInstall(String url, String name, long expectedSize) {
        JSONObject res = new JSONObject();
        try {
            if (url == null || url.isEmpty()) {
                // 没传就现查一次
                JSONObject info = check();
                JSONArray assets = info.optJSONArray("assets");
                if (assets == null || assets.length() == 0) throw new Exception("没有可下载的安卓安装包");
                url = assets.getJSONObject(0).optString("url");
                name = assets.getJSONObject(0).optString("name", "update.apk");
            }
            if (expectedSize <= 0) {
                // 前端没带大小时，用发布信息里的资产 size 兜底，防止下载被截断
                try {
                    JSONObject info = check();
                    JSONArray as = info.optJSONArray("assets");
                    if (as != null) {
                        for (int i = 0; i < as.length(); i++) {
                            JSONObject a = as.optJSONObject(i);
                            if (a == null) continue;
                            String u = a.optString("url", "");
                            if (url == null || url.equals(u)) {
                                expectedSize = a.optLong("size", 0L);
                                break;
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
            File out = new File(Core.ctx.getCacheDir(), name == null || name.isEmpty() ? "update.apk" : name);
            Core.log("开始下载更新包...");
            if (!Http.download(url, out, (done, total) -> {
                if (total > 0) {
                    JSONObject p = new JSONObject();
                    try {
                        p.put("pct", (int) (done * 100 / total));
                    } catch (Exception ignored) {}
                }
            }, 3)) throw new Exception("更新包下载失败");
            // 大小对不上说明被截断（网络中断/CDN 提前结束），直接报错而不是让系统安装器去解析坏包
            if (expectedSize > 0 && out.length() != expectedSize) {
                out.delete();
                throw new Exception("更新包不完整（" + out.length() + "/" + expectedSize + " 字节），请重试");
            }
            if (!isValidApk(out)) {
                long bad = out.length();
                out.delete();
                throw new Exception("更新包损坏（" + bad + " 字节，无法解析），请重试或到发布页手动下载");
            }
            MainActivity.installApk(out);
            res.put("success", true);
            res.put("path", out.getAbsolutePath());
        } catch (Exception e) {
            try {
                res.put("success", false);
                res.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {}
        }
        return res;
    }

    /** 用系统解析器验证 APK：能拿到包名说明结构完整，截断/HTML 页面都会返回 null。 */
    static boolean isValidApk(File apk) {
        try {
            if (!apk.isFile() || apk.length() < 1024 * 64) return false;
            java.io.FileInputStream in = new java.io.FileInputStream(apk);
            try {
                byte[] head = new byte[4];
                if (in.read(head) != 4) return false;
                // ZIP 魔数 PK
                if (head[0] != 'P' || head[1] != 'K' || head[2] != 3 || head[3] != 4) return false;
            } finally {
                in.close();
            }
            android.content.pm.PackageInfo pi = Core.ctx.getPackageManager()
                    .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            return pi != null && pi.packageName != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 不解 DNS 也能拿到版本号：/releases/latest 会 302 到 /releases/tag/<tag>。 */
    private static String latestTagViaRedirect(String repo) {
        try {
            java.net.HttpURLConnection c = Http.open(
                    "https://github.com/" + repo + "/releases/latest", 12000);
            c.setInstanceFollowRedirects(false);
            int code = c.getResponseCode();
            String loc = c.getHeaderField("Location");
            c.disconnect();
            if (code >= 300 && code < 400 && loc != null && loc.contains("/tag/")) {
                return loc.substring(loc.lastIndexOf("/tag/") + 5);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String stripV(String v) {
        String s = v == null ? "" : v.trim();
        return s.replaceFirst("^[vV]", "");
    }

    /** 只在安卓版本线内部比较：先比基础版本号 1.3.3，再比 android.24 的构建号。 */
    private static boolean isNewerVersion(String latest, String current) {
        String lb = stripV(latest);
        String cb = stripV(current);
        if (lb.isEmpty()) return false;
        int cmp = compare(lb.replaceFirst("-.*$", ""), cb.replaceFirst("-.*$", ""));
        if (cmp != 0) return cmp > 0;
        Integer ln = androidBuild(lb);
        Integer cn = androidBuild(cb);
        if (ln != null && cn != null) return ln > cn;
        return false;
    }

    private static Integer androidBuild(String v) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("android\\.(\\d+)").matcher(v == null ? "" : v);
        if (!m.find()) return null;
        try { return Integer.parseInt(m.group(1)); } catch (Exception e) { return null; }
    }

    private static int compare(String a, String b) {
        String[] x = a.split("[.\\-+]");
        String[] y = b.split("[.\\-+]");
        int n = Math.max(x.length, y.length);
        for (int i = 0; i < n; i++) {
            int xi = i < x.length ? num(x[i]) : 0;
            int yi = i < y.length ? num(y[i]) : 0;
            if (xi != yi) return xi > yi ? 1 : -1;
        }
        return 0;
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9]", ""));
        } catch (Exception e) {
            return 0;
        }
    }
}
