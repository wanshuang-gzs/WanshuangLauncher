package com.wanshuang.launcher;

import org.json.JSONObject;

import java.net.URLEncoder;

/**
 * 微软账号登录：OAuth2 授权码 → Xbox Live → XSTS → Minecraft Services。
 * 与 PC 版（msmc）等价，只是把弹窗换成系统 WebView。
 */
public final class Auth {

    // Minecraft 官方客户端的 Live client id（免注册应用）
    static final String CLIENT_ID = "00000000402b5328";
    static final String REDIRECT = "https://login.live.com/oauth20_desktop.srf";
    static final String SCOPE = "service::user.auth.xboxlive.com::MBI_SSL";

    private Auth() {}

    static String authorizeUrl() {
        return "https://login.live.com/oauth20_authorize.srf"
                + "?client_id=" + CLIENT_ID
                + "&response_type=code"
                + "&scope=" + URLEncoder.encode(SCOPE)
                + "&redirect_uri=" + URLEncoder.encode(REDIRECT)
                + "&prompt=select_account";
    }

    interface Logger { void log(String msg); }

    /** 授权码换 token，再用 token 链式换取 Minecraft 账号信息。 */
    static JSONObject loginWithCode(String code, Logger log) throws Exception {
        String form = "grant_type=authorization_code"
                + "&code=" + URLEncoder.encode(code)
                + "&client_id=" + CLIENT_ID
                + "&redirect_uri=" + URLEncoder.encode(REDIRECT)
                + "&scope=" + URLEncoder.encode(SCOPE);
        JSONObject token = new JSONObject(Http.postForm("https://login.live.com/oauth20_token.srf", form));
        return finishLogin(token.optString("access_token"), token.optString("refresh_token"), log);
    }

    static JSONObject loginWithRefresh(String refreshToken, Logger log) throws Exception {
        String form = "grant_type=refresh_token"
                + "&refresh_token=" + URLEncoder.encode(refreshToken)
                + "&client_id=" + CLIENT_ID
                + "&redirect_uri=" + URLEncoder.encode(REDIRECT)
                + "&scope=" + URLEncoder.encode(SCOPE);
        JSONObject token = new JSONObject(Http.postForm("https://login.live.com/oauth20_token.srf", form));
        return finishLogin(token.optString("access_token"), token.optString("refresh_token", refreshToken), log);
    }

    /** token 链：XBL → XSTS → Minecraft */
    private static JSONObject finishLogin(String liveToken, String refreshToken, Logger log) throws Exception {
        if (liveToken == null || liveToken.isEmpty()) throw new Exception("获取微软 access_token 失败");
        log.log("OAuth: 已获取 Live token，正在验证 Xbox 账号...");

        JSONObject xblBody = new JSONObject();
        JSONObject props = new JSONObject();
        props.put("AuthMethod", "RPS");
        props.put("SiteName", "user.auth.xboxlive.com");
        props.put("RpsTicket", "d=" + liveToken);
        xblBody.put("Properties", props);
        xblBody.put("RelyingParty", "http://auth.xboxlive.com");
        xblBody.put("TokenType", "JWT");
        JSONObject xbl = Http.postJson("https://user.auth.xboxlive.com/user/authenticate", xblBody);
        String xblToken = xbl.optString("Token");
        if (xblToken.isEmpty()) throw new Exception("Xbox Live 验证失败");

        log.log("OAuth: 正在获取 XSTS 令牌...");
        JSONObject xstsBody = new JSONObject();
        JSONObject xstsProps = new JSONObject();
        xstsProps.put("SandboxId", "RETAIL");
        org.json.JSONArray userTokens = new org.json.JSONArray();
        userTokens.put(xblToken);
        xstsProps.put("UserTokens", userTokens);
        xstsBody.put("Properties", xstsProps);
        xstsBody.put("RelyingParty", "rp://api.minecraftservices.com/");
        xstsBody.put("TokenType", "JWT");
        JSONObject xsts = Http.postJson("https://xsts.auth.xboxlive.com/xsts/authorize", xstsBody);
        String xstsToken = xsts.optString("Token");
        String uhs = xsts.optJSONObject("DisplayClaims") == null ? ""
                : xsts.optJSONObject("DisplayClaims").optJSONArray("xui").optJSONObject(0).optString("uhs");
        if (xstsToken.isEmpty()) throw new Exception("XSTS 验证失败（该账号可能没有 Xbox 档案）");

        log.log("OAuth: 正在获取 Minecraft 令牌...");
        JSONObject mcBody = new JSONObject();
        mcBody.put("identityToken", "XBL3.0 x=" + uhs + ";" + xstsToken);
        JSONObject mc = Http.postJson("https://api.minecraftservices.com/authentication/login_with_xbox", mcBody);
        String mcToken = mc.optString("access_token");
        if (mcToken.isEmpty()) throw new Exception("Minecraft 令牌获取失败");

        JSONObject profile;
        try {
            profile = Http.getJsonAuth("https://api.minecraftservices.com/minecraft/profile", mcToken);
        } catch (Exception e) {
            throw new Exception("该微软账号没有 Minecraft: Java 版（未购买或被限制）");
        }
        String name = profile.optString("name");
        String uuid = profile.optString("id");
        log.log("OAuth: 登录成功 " + name);

        JSONObject out = new JSONObject();
        out.put("name", name);
        out.put("uuid", uuid);
        out.put("token", mcToken);
        out.put("refresh", refreshToken);
        out.put("avatar", "https://mc-heads.net/avatar/" + uuid + "/64");
        out.put("type", "microsoft");
        return out;
    }
}