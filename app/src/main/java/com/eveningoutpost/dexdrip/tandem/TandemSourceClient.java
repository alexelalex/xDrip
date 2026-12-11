package com.eveningoutpost.dexdrip.tandem;

import android.util.Base64;

import com.eveningoutpost.dexdrip.models.JoH;
import com.eveningoutpost.dexdrip.models.UserError;
import com.eveningoutpost.dexdrip.utilitymodels.Pref;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;

import okhttp3.Cookie;
import okhttp3.CookieJar;
import okhttp3.FormBody;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Tandem Source (cloud) client: login, then read the latest IOB snapshot from pump logs.
 * Endpoints and flow follow jwoglom/tconnectsync (MIT).
 */
public class TandemSourceClient {

    private static final String TAG = "TandemSource";
    private static final String UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36";
    private static final String LOGIN_PAGE = "https://sso.tandemdiabetes.com/";
    // Events whose properties carry an "iob" field: BG, bolus completed/activated/requested, extended bolus.
    private static final String IOB_EVENT_CODES = "16,20,21,55,59,64";

    private static final class Region {
        final String auth, clientId, source, redirect;

        Region(String auth, String clientId, String source, String redirect) {
            this.auth = auth;
            this.clientId = clientId;
            this.source = source;
            this.redirect = redirect;
        }
    }

    private static final Region US = new Region("https://tdcservices.tandemdiabetes.com/accounts/api/",
            "0oa4wnbvtladeyVZX4h7", "https://source.tandemdiabetes.com/", "https://sso.tandemdiabetes.com/auth/callback");
    private static final Region EU = new Region("https://tdcservices.eu.tandemdiabetes.com/accounts/api/",
            "1519e414-eeec-492e-8c5e-97bea4815a10", "https://source.eu.tandemdiabetes.com/", "https://source.eu.tandemdiabetes.com/authorize/callback");

    public static final class IobSnapshot {
        public final double iob;
        public final long timestamp;

        IobSnapshot(double iob, long timestamp) {
            this.iob = iob;
            this.timestamp = timestamp;
        }
    }

    private static volatile TandemSourceClient instance;

    public static volatile String lastStatus = "Not started";
    public static volatile long lastPoll = 0;
    public static volatile IobSnapshot lastSnapshot = null;
    public static volatile String lastUpload = null;

    public static synchronized TandemSourceClient get() {
        if (instance == null) {
            instance = new TandemSourceClient(
                    Pref.getString(TandemEntry.PREF_SOURCE_EMAIL, "").trim(),
                    Pref.getString(TandemEntry.PREF_SOURCE_PASSWORD, ""),
                    "eu".equalsIgnoreCase(Pref.getString(TandemEntry.PREF_SOURCE_REGION, "us")) ? EU : US);
        }
        return instance;
    }

    public static synchronized void reset() {
        instance = null;
    }

    private final String email, password;
    private final Region region;
    private final OkHttpClient http;
    private String accessToken;
    private long accessExpires;
    private String pumperId;
    private String deviceId;

    private TandemSourceClient(String email, String password, Region region) {
        this.email = email;
        this.password = password;
        this.region = region;
        final Map<String, List<Cookie>> store = new HashMap<>();
        this.http = new OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .cookieJar(new CookieJar() {
                    @Override
                    public synchronized void saveFromResponse(HttpUrl url, List<Cookie> cookies) {
                        for (Cookie c : cookies) {
                            final List<Cookie> list = store.computeIfAbsent(c.domain(), k -> new ArrayList<>());
                            final Iterator<Cookie> it = list.iterator();
                            while (it.hasNext()) if (it.next().name().equals(c.name())) it.remove();
                            list.add(c);
                        }
                    }

                    @Override
                    public synchronized List<Cookie> loadForRequest(HttpUrl url) {
                        final List<Cookie> out = new ArrayList<>();
                        for (List<Cookie> list : store.values()) {
                            for (Cookie c : list) if (c.matches(url)) out.add(c);
                        }
                        return out;
                    }
                })
                .build();
    }

    // Blocking; call off the main thread.
    public synchronized IobSnapshot poll() {
        lastPoll = JoH.tsl();
        try {
            if (email.isEmpty() || password.isEmpty()) {
                lastStatus = "Email or password not set";
                return null;
            }
            if (accessToken == null || JoH.tsl() > accessExpires - 5 * 60_000) {
                login();
            }
            if (deviceId == null) {
                findPump();
            }
            final IobSnapshot snap = latestIob();
            lastSnapshot = snap;
            lastStatus = snap == null ? "OK, no IOB events in the last two days" : "OK";
            return snap;
        } catch (AuthException e) {
            accessToken = null;
            lastStatus = "Login failed: " + e.getMessage();
            UserError.Log.e(TAG, lastStatus);
        } catch (Exception e) {
            lastStatus = "Error: " + e.getMessage();
            UserError.Log.e(TAG, "poll: " + e);
        }
        return null;
    }

    private static class AuthException extends IOException {
        AuthException(String msg) {
            super(msg);
        }
    }

    private void login() throws IOException {
        accessToken = null;
        try (Response r = http.newCall(new Request.Builder().url(LOGIN_PAGE).header("User-Agent", UA).build()).execute()) {
            UserError.Log.d(TAG, "login page " + r.code());
        }

        final JSONObject creds = new JSONObject();
        try {
            creds.put("username", email);
            creds.put("password", password);
        } catch (Exception e) {
            throw new IOException(e);
        }
        final String loginBody;
        try (Response r = http.newCall(new Request.Builder()
                .url(region.auth + "login")
                .header("User-Agent", UA)
                .header("Referer", LOGIN_PAGE)
                .post(RequestBody.create(creds.toString(), MediaType.get("application/json")))
                .build()).execute()) {
            loginBody = r.body().string();
            if (r.code() != 200 || !loginBody.contains("\"SUCCESS\"")) {
                throw new AuthException("HTTP " + r.code() + " " + loginBody.substring(0, Math.min(200, loginBody.length())));
            }
        }

        final String verifier = randomUrlSafe(64);
        final String challenge = urlSafe(sha256(verifier));
        String url = region.auth + "connect/authorize?client_id=" + enc(region.clientId)
                + "&response_type=code&scope=" + enc("openid profile email")
                + "&redirect_uri=" + enc(region.redirect)
                + "&code_challenge=" + enc(challenge) + "&code_challenge_method=S256";

        String code = null;
        for (int hop = 0; hop < 10 && code == null; hop++) {
            final HttpUrl current = HttpUrl.get(url);
            final String found = current.queryParameter("code");
            if (found != null && url.startsWith(region.redirect)) {
                code = found;
                break;
            }
            try (Response r = http.newCall(new Request.Builder().url(current).header("User-Agent", UA).header("Referer", LOGIN_PAGE).build()).execute()) {
                final String location = r.header("Location");
                if (r.isRedirect() && location != null) {
                    url = current.resolve(location).toString();
                } else {
                    throw new AuthException("authorize stopped at HTTP " + r.code() + " without a code");
                }
            }
        }
        if (code == null) throw new AuthException("authorize: too many redirects");

        try (Response r = http.newCall(new Request.Builder()
                .url(region.auth + "connect/token")
                .header("User-Agent", UA)
                .post(new FormBody.Builder()
                        .add("grant_type", "authorization_code")
                        .add("client_id", region.clientId)
                        .add("code", code)
                        .add("redirect_uri", region.redirect)
                        .add("code_verifier", verifier)
                        .build())
                .build()).execute()) {
            final String body = r.body().string();
            if (r.code() / 100 != 2) throw new AuthException("token HTTP " + r.code());
            final JSONObject json = new JSONObject(body);
            accessToken = json.getString("access_token");
            accessExpires = JoH.tsl() + json.optLong("expires_in", 3600) * 1000;
            // The id_token came straight from the token endpoint over TLS; only its claims are needed.
            final String[] parts = json.getString("id_token").split("\\.");
            final JSONObject claims = new JSONObject(new String(Base64.decode(parts[1], Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING), StandardCharsets.UTF_8));
            pumperId = claims.getString("pumperId");
            UserError.Log.d(TAG, "Logged in");
        } catch (AuthException e) {
            throw e;
        } catch (Exception e) {
            throw new AuthException("token parse: " + e.getMessage());
        }
    }

    private String apiGet(String path) throws IOException {
        try (Response r = http.newCall(new Request.Builder()
                .url(region.source + path)
                .header("User-Agent", UA)
                .header("Authorization", "Bearer " + accessToken)
                .header("Origin", region.source.substring(0, region.source.length() - 1))
                .header("Referer", region.source)
                .build()).execute()) {
            final String body = r.body().string();
            if (r.code() == 401) {
                accessToken = null;
                throw new AuthException("session expired");
            }
            if (r.code() != 200) throw new IOException("HTTP " + r.code() + " for " + path);
            return body;
        }
    }

    // Picks the pump that uploaded most recently.
    private void findPump() throws Exception {
        final JSONArray pumps = new JSONObject(apiGet("api/reports/bff/pumper/" + pumperId)).optJSONArray("pumps");
        if (pumps == null || pumps.length() == 0) throw new IOException("no pumps on this Tandem account");
        String best = null, bestDate = "";
        for (int i = 0; i < pumps.length(); i++) {
            final JSONObject p = pumps.getJSONObject(i);
            final String d = p.optString("maxDateOfEvents", "");
            if (best == null || d.compareTo(bestDate) > 0) {
                best = p.getString("assignmentId");
                bestDate = d;
                lastUpload = p.optString("lastUploadDate", null);
            }
        }
        deviceId = best;
    }

    private IobSnapshot latestIob() throws Exception {
        final SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        day.setTimeZone(TimeZone.getTimeZone("UTC"));
        final long now = JoH.tsl();
        final String path = "api/reports/bff/pump-logs/" + deviceId
                + "?pumperId=" + enc(pumperId)
                + "&startDate=" + enc(day.format(new Date(now - 86_400_000L)) + "T00:00:00Z")
                + "&endDate=" + enc(day.format(new Date(now + 86_400_000L)) + "T23:59:59Z")
                + "&eventCodes=" + enc(IOB_EVENT_CODES);
        return parseLatestIob(new JSONObject(apiGet(path)), TimeZone.getDefault());
    }

    // pumpDateTime is the pump's local wall-clock time with no zone; assume it matches the phone.
    static IobSnapshot parseLatestIob(JSONObject response, TimeZone pumpZone) throws Exception {
        final JSONArray events = response.optJSONArray("events");
        if (events == null) return null;
        final SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
        fmt.setTimeZone(pumpZone);
        IobSnapshot best = null;
        long bestSeq = -1;
        for (int i = 0; i < events.length(); i++) {
            final JSONObject e = events.getJSONObject(i);
            final Double iob = findIob(e.optJSONObject("eventProperties"));
            if (iob == null) continue;
            final String when = e.optString("pumpDateTime", "");
            if (when.length() < 19) continue;
            final long ts = fmt.parse(when.substring(0, 19)).getTime();
            final long seq = e.optLong("sequenceNumber", -1);
            if (best == null || ts > best.timestamp || (ts == best.timestamp && seq > bestSeq)) {
                best = new IobSnapshot(iob, ts);
                bestSeq = seq;
            }
        }
        return best;
    }

    private static Double findIob(JSONObject props) {
        if (props == null) return null;
        final Iterator<String> keys = props.keys();
        while (keys.hasNext()) {
            final String k = keys.next();
            if (k.replace("_", "").equalsIgnoreCase("iob")) {
                final double v = props.optDouble(k, Double.NaN);
                return Double.isNaN(v) || v < 0 || v > 100 ? null : v;
            }
        }
        return null;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String randomUrlSafe(int bytes) {
        final byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        return urlSafe(b);
    }

    private static String urlSafe(byte[] b) {
        return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.US_ASCII));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
