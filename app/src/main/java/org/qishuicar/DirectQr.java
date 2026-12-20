package org.qishuicar;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Pure-HTTP direct QR login against Qishui passport (no private bridge or QR library required).
 * Persists device_id/install_id so passport risk control treats this device consistently.
 */
final class DirectQr {
    private static final String API_BASE = "https://api.qishui.com";
    private static final String UA = "LunaPC/3.0.0(290101097)";
    private static final String PREF_COOKIE = "direct_cookie";
    private static final String PREF_DID = "qr_device_id";
    private static final String PREF_IID = "qr_install_id";
    private static final SecureRandom RNG = new SecureRandom();

    static final class Session {
        final String token;
        final byte[] pngBytes;
        final boolean isFrontier;
        final String deviceId;
        final String installId;
        final String msToken;
        final String portraitId;
        final Map<String, String> cookies = new LinkedHashMap<>();

        Session(String token, byte[] pngBytes, boolean isFrontier, String deviceId,
                String installId, String msToken, String portraitId) {
            this.token = token;
            this.pngBytes = pngBytes;
            this.isFrontier = isFrontier;
            this.deviceId = deviceId;
            this.installId = installId;
            this.msToken = msToken;
            this.portraitId = portraitId;
        }
    }

    static final class Poll {
        final String status;
        final int pollMs;

        Poll(String status, int pollMs) {
            this.status = status;
            this.pollMs = pollMs;
        }
    }

    private DirectQr() {}

    static boolean isLoggedIn(Context context) {
        return hasSessionKey(cookie(context));
    }

    static String cookie(Context context) {
        return Catalog.config(context).getString(PREF_COOKIE, "");
    }

    static void logout(Context context) {
        Catalog.config(context).edit().remove(PREF_COOKIE).apply();
        AppLog.i("auth", "direct logout");
    }

    private static String[] deviceIdentity(Context context) {
        SharedPreferences prefs = Catalog.config(context);
        String did = prefs.getString(PREF_DID, "");
        String iid = prefs.getString(PREF_IID, "");
        if (!did.matches("[0-9]{16}")) did = randomDigits(16);
        if (!iid.matches("[0-9]{15}")) iid = randomDigits(15);
        prefs.edit().putString(PREF_DID, did).putString(PREF_IID, iid).apply();
        return new String[]{did, iid};
    }

    static Session start(Context context) throws Exception {
        String[] id = deviceIdentity(context);
        String msToken = randomMsToken();
        String portrait = UUID.randomUUID().toString() + ".login";
        Session session = new Session("", new byte[0], false, id[0], id[1], msToken, portrait);

        Map<String, String> extra = new LinkedHashMap<>();
        extra.put("next", API_BASE);
        extra.put("need_logo", "false");
        extra.put("need_short_url", "false");
        JSONObject payload = passport(session, "GET", "/passport/web/get_qrcode/", extra, null);
        JSONObject data = payload.optJSONObject("data");
        String msg = payload.optString("message");
        int err = data == null ? -1 : data.optInt("error_code", 0);
        String token = data == null ? "" : data.optString("token").trim();
        if (!"success".equals(msg) || err != 0 || token.isEmpty()) {
            AppLog.w("auth", "direct qr create err=" + err);
            throw new Catalog.ApiException("获取二维码失败，请稍后重试");
        }
        String rawQr = data.optString("qrcode").trim();
        int comma = rawQr.indexOf(',');
        if (comma >= 0) rawQr = rawQr.substring(comma + 1);
        byte[] png = Base64.decode(rawQr, Base64.DEFAULT);
        if (png == null || png.length < 16) {
            throw new Catalog.ApiException("二维码图片无效，请刷新");
        }
        Session out = new Session(token, png, data.optBoolean("is_frontier"),
                id[0], id[1], msToken, portrait);
        out.cookies.putAll(session.cookies);
        AppLog.i("auth", "direct qr created pngBytes=" + png.length);
        return out;
    }

    static Poll poll(Context context, Session session) throws Exception {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("need_logo", "false");
        body.put("need_short_url", "false");
        body.put("is_frontier", session.isFrontier ? "true" : "false");
        body.put("token", session.token);
        body.put("is_new_login", "1");
        body.put("next", API_BASE);

        JSONObject payload = passport(session, "POST", "/passport/web/check_qrconnect/", null, body);
        JSONObject data = payload.optJSONObject("data");
        if (data == null) return new Poll("failed", 3000);
        int err = data.optInt("error_code", 0);
        String raw = data.optString("status", "").toLowerCase(Locale.ROOT).trim();
        boolean confirmed = "3".equals(raw) || "confirmed".equals(raw) || "success".equals(raw);

        if (err == 2046) {
            AppLog.i("auth", "direct qr needs second verify (2046)");
            return new Poll("verify_host", 5000);
        }
        if (err == 2 || "expired".equals(raw) || "expire".equals(raw) || "timeout".equals(raw)) {
            AppLog.i("auth", "direct qr expired");
            return new Poll("expired", 3000);
        }
        if ("refused".equals(raw) || "canceled".equals(raw) || "cancelled".equals(raw)) {
            AppLog.i("auth", "direct qr canceled");
            return new Poll("canceled", 3000);
        }
        if (err == 7 && !confirmed) {
            AppLog.i("auth", "direct qr rate_limited -> backoff 5s");
            return new Poll("waiting", 5000);
        }
        if (err != 0 && !confirmed) {
            AppLog.w("auth", "direct qr err=" + err);
            return new Poll("failed", 3000);
        }
        if (confirmed) {
            String redirect = data.optString("redirect_url", "").trim();
            if (!redirect.isEmpty()) followTrustedRedirect(session, redirect);
            String merged = formatCookies(session.cookies);
            if (!hasSessionKey(merged)) {
                AppLog.w("auth", "direct qr confirmed without session cookie");
                return new Poll("failed", 3000);
            }
            Catalog.config(context).edit().putString(PREF_COOKIE, merged).apply();
            AppLog.i("auth", "direct qr login success");
            return new Poll("success", 3000);
        }
        if ("scanned".equals(raw) || "2".equals(raw)) {
            return new Poll("scanned", 3000);
        }
        return new Poll("waiting", 3000);
    }

    private static void followTrustedRedirect(Session session, String rawUrl) {
        try {
            Uri uri = Uri.parse(rawUrl);
            if (!Catalog.isHttps(uri)) return;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (!(host.equals("api.qishui.com") || host.endsWith(".qishui.com")
                    || host.equals("qishui.com") || host.endsWith(".douyin.com"))) return;
            HttpURLConnection conn = (HttpURLConnection) new URL(rawUrl).openConnection();
            try {
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(10000);
                conn.setRequestProperty("User-Agent", UA);
                conn.setRequestProperty("Accept", "application/json, text/javascript");
                String ck = formatCookies(session.cookies);
                if (!ck.isEmpty()) conn.setRequestProperty("Cookie", ck);
                conn.getResponseCode();
                collectCookies(conn, session.cookies);
            } finally {
                conn.disconnect();
            }
        } catch (Exception ignored) {
            // Keep cookies already collected.
        }
    }

    private static JSONObject passport(Session session, String method, String path,
                                       Map<String, String> extra, Map<String, String> bodyMap) throws Exception {
        String trace = UUID.randomUUID().toString().replace("-", "");
        Map<String, String> params = new LinkedHashMap<>();
        params.put("passport_jssdk_version", "2.4.13");
        params.put("passport_jssdk_type", "normal");
        params.put("is_from_ttaccountsdk", "1");
        params.put("aid", "386088");
        params.put("language", "zh");
        params.put("account_sdk_source", "web");
        params.put("p_js_v", "2.4.13");
        params.put("p_js_t", "pro");
        params.put("p_zt", "3.3.5");
        params.put("p_ver", "1.0.29");
        params.put("request_host", "app://resources");
        params.put("p_bd", "1.0.0.41");
        params.put("is_new_login", "1");
        params.put("is_from_iesaccountsaas", "1");
        params.put("device_platform", "PC");
        params.put("version_code", "3.5.2");
        params.put("account_sdk_source_info", "00");
        params.put("biz_trace_id", trace);
        params.put("device_id", session.deviceId);
        params.put("install_id", session.installId);
        params.put("did", session.deviceId);
        params.put("iid", session.installId);
        params.put("msToken", session.msToken);
        if (extra != null) params.putAll(extra);

        String url = API_BASE + path + "?" + encodeForm(params);
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(12000);
            conn.setRequestMethod(method);
            conn.setRequestProperty("Accept", "application/json, text/javascript");
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("x-tt-passport-verify-portrait", session.portraitId);
            conn.setRequestProperty("x-tt-passport-trace-id", trace);
            String ck = formatCookies(session.cookies);
            if (!ck.isEmpty()) conn.setRequestProperty("Cookie", ck);
            if (bodyMap != null) {
                byte[] bodyBytes = encodeForm(bodyMap).getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(bodyBytes.length);
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                conn.setRequestProperty("x-ss-stub", md5Upper(bodyBytes));
                try (OutputStream out = conn.getOutputStream()) { out.write(bodyBytes); }
            }
            int status = conn.getResponseCode();
            collectCookies(conn, session.cookies);
            if (status < 200 || status >= 300) {
                AppLog.w("auth", "passport http=" + status);
                throw new Catalog.ApiException("登录服务暂不可用（HTTP " + status + "）");
            }
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (out.size() + n > 512 * 1024) throw new Catalog.ApiException("登录响应过大");
                    out.write(buf, 0, n);
                }
                return new JSONObject(out.toString("UTF-8"));
            }
        } catch (IOException e) {
            if (!(e instanceof Catalog.ApiException)) {
                AppLog.w("auth", "passport io=" + e.getClass().getSimpleName());
            }
            throw e;
        } finally {
            conn.disconnect();
        }
    }

    private static void collectCookies(HttpURLConnection conn, Map<String, String> target) {
        Map<String, List<String>> headers = conn.getHeaderFields();
        if (headers == null) return;
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey() == null || !e.getKey().equalsIgnoreCase("Set-Cookie")) continue;
            if (e.getValue() == null) continue;
            for (String header : e.getValue()) {
                if (header == null) continue;
                int semi = header.indexOf(';');
                String pair = semi >= 0 ? header.substring(0, semi) : header;
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String name = pair.substring(0, eq).trim();
                String value = pair.substring(eq + 1).trim();
                if (!name.isEmpty() && !value.isEmpty()) target.put(name, value);
            }
        }
    }

    private static String formatCookies(Map<String, String> cookies) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : cookies.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    private static boolean hasSessionKey(String cookie) {
        if (cookie == null || cookie.isEmpty()) return false;
        for (String part : cookie.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String k = part.substring(0, eq).trim();
            String v = part.substring(eq + 1).trim();
            if (!v.isEmpty() && (k.equals("sessionid") || k.equals("sessionid_ss")
                    || k.equals("sid_tt") || k.equals("sid_guard"))) return true;
        }
        return false;
    }

    private static String encodeForm(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(Uri.encode(e.getKey())).append('=').append(Uri.encode(e.getValue()));
        }
        return sb.toString();
    }

    private static String md5Upper(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("MD5").digest(data);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : digest) sb.append(String.format(Locale.ROOT, "%02X", b & 0xff));
        return sb.toString();
    }

    private static String randomDigits(int len) {
        StringBuilder sb = new StringBuilder(len);
        sb.append((char) ('1' + RNG.nextInt(9)));
        for (int i = 1; i < len; i++) sb.append((char) ('0' + RNG.nextInt(10)));
        return sb.toString();
    }

    private static String randomMsToken() {
        byte[] buf = new byte[66];
        RNG.nextBytes(buf);
        return Base64.encodeToString(buf, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }
}
