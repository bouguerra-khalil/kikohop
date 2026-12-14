package local.yt2st;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Source 2: YouTube "Lounge" remote-control protocol (what "Link with TV code" uses).
 * Paired once with the TV code; afterwards it reconnects by itself and reports
 * nowPlaying / onStateChange events (videoId, currentTime, state).
 */
final class LoungeClient extends Thread {
    interface Listener { void onLoungeVideo(String videoId, double currentTime, int state); }

    private static final String BASE = "https://www.youtube.com/api/lounge";
    private static final String NAME = "KikoHop";
    static boolean DEBUG_EVENTS = false;
    /** YouTube state code while an ad plays (also used for adPlaying events). */
    static final int STATE_AD = 1081;

    private final Context ctx;
    private final Listener listener;
    private volatile boolean running = true;
    private volatile HttpURLConnection pollConn;

    private String token, sid, gsession, deviceId;
    private long aid = -1;
    private int rid = 1;
    private String currentVideoId;

    LoungeClient(Context ctx, Listener l) {
        super("yt2st-lounge");
        this.ctx = ctx.getApplicationContext();
        this.listener = l;
        setDaemon(true);
    }

    void shutdown() {
        running = false;
        HttpURLConnection c = pollConn;
        if (c != null) c.disconnect();
        interrupt();
    }

    // ---------------- pairing (called from the status screen) ----------------

    /** Pairs with the TV code shown in YouTube > Settings > Link with TV code. Returns the screen name. */
    static String pair(Context ctx, String code) throws Exception {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("pairing_code", code.replaceAll("[^0-9]", ""));
        JSONObject screen = new JSONObject(post(BASE + "/pairing/get_screen", body)).getJSONObject("screen");
        Status.prefs(ctx).edit()
                .putString("screenId", screen.getString("screenId"))
                .putString("screenName", screen.optString("name", "TV"))
                .apply();
        return screen.optString("name", "TV");
    }

    static void unpair(Context ctx) {
        Status.prefs(ctx).edit().remove("screenId").remove("screenName").apply();
    }

    static boolean isPaired(Context ctx) {
        return Status.prefs(ctx).getString("screenId", null) != null;
    }

    // ---------------- main loop ----------------

    @Override public void run() {
        current = this;
        SharedPreferences p = Status.prefs(ctx);
        deviceId = p.getString("deviceId", null);
        if (deviceId == null) {
            deviceId = UUID.randomUUID().toString();
            p.edit().putString("deviceId", deviceId).apply();
        }
        long backoff = 2000;
        while (running) {
            String screenId = p.getString("screenId", null);
            if (screenId == null) {
                Status.loungeState = "not paired (pair from this screen with the TV code)";
                sleepQuietly(5000);
                continue;
            }
            if (Status.logRouteAvailable()) {
                // While connected, YouTube refuses to play Shorts. A log source covers redirects, so stay
                // off and only connect briefly when asked for the resume position of a selected video.
                Status.loungeState = "standby (log source active; keeps Shorts working)";
                if (snapshotRequested) {
                    snapshotRequested = false;
                    snapshot(screenId);
                }
                sleepQuietly(100);
                continue;
            }
            try {
                Status.loungeState = "refreshing token";
                refreshToken(screenId);
                Status.loungeState = "connecting";
                bind();
                Status.loungeState = "connected";
                backoff = 2000;
                while (running && sid != null && !Status.logRouteAvailable()) poll();
                if (sid != null) terminate();   // relay came up (or shutdown): leave the TV's device list
            } catch (Exception e) {
                if (Status.logRouteAvailable() && sid != null) {
                    terminate();            // poll was cut by yieldToRelay()
                    continue;
                }
                Status.loungeState = "error: " + e.getMessage() + " (retrying)";
                sid = null;
            }
            sleepQuietly(backoff);
            backoff = Math.min(backoff * 2, 120000);
        }
        Status.loungeState = "stopped";
    }

    // ---------------- on-demand snapshot (log route active) ----------------

    private volatile boolean snapshotRequested;
    private volatile boolean snapshotDone;
    private static final long SNAPSHOT_MS = 3500;

    /** Ask for a short connection to read YouTube's nowPlaying/currentTime (resume position). */
    static void requestSnapshot() { requestSnapshot(false, SNAPSHOT_MS); }

    /**
     * @param stopVideoAfter send "stopVideo" to YouTube before leaving (async mode: YouTube was not sent Back).
     * @param maxMs          how long the snapshot may stay connected.
     */
    static void requestSnapshot(boolean stopVideoAfter, long maxMs) {
        LoungeClient l = current;
        if (l == null || !isPaired(l.ctx)) return;
        l.snapshotDone = false;
        l.snapshotStopVideo = stopVideoAfter;
        l.snapshotMs = maxMs;
        l.snapshotRequested = true;
    }

    private volatile boolean snapshotStopVideo;
    private volatile long snapshotMs = SNAPSHOT_MS;

    /** The dispatcher got what it needed: end the snapshot connection now. */
    static void endSnapshot() {
        LoungeClient l = current;
        if (l == null) return;
        l.snapshotDone = true;
        HttpURLConnection c = l.pollConn;
        if (c != null) c.disconnect();
    }

    private void snapshot(String screenId) {
        long deadline = System.currentTimeMillis() + snapshotMs;
        try {
            if (token == null || System.currentTimeMillis() - tokenAt > 30 * 60_000) refreshToken(screenId);
            bind();                                    // initial events include nowPlaying + currentTime
            final long until = deadline;
            Thread watchdog = new Thread(() -> {       // hard stop at the deadline
                try { Thread.sleep(Math.max(0, until - System.currentTimeMillis())); } catch (InterruptedException ignored) {}
                endSnapshot();
            });
            watchdog.setDaemon(true);
            watchdog.start();
            while (!snapshotDone && sid != null && System.currentTimeMillis() < deadline) {
                poll((int) Math.max(300, deadline - System.currentTimeMillis()));
            }
        } catch (Exception e) {
            if (!snapshotDone) Status.event("lounge snapshot: " + e.getMessage());
            if (e.getMessage() != null && e.getMessage().contains("401")) token = null;
        } finally {
            if (sid != null && snapshotStopVideo) {
                try { command("stopVideo"); Status.event("lounge: asked YouTube to stop its player"); }
                catch (Exception e) { Status.event("lounge: stopVideo failed: " + e.getMessage()); }
            }
            if (sid != null) terminateQuietly();
        }
    }

    /** Sends a remote-control command (e.g. stopVideo, pause) on the current session. */
    private void command(String cmd) throws Exception {
        Map<String, String> q = sessionParams();
        q.put("RID", String.valueOf(++rid));
        Map<String, String> body = new LinkedHashMap<>();
        body.put("count", "1");
        body.put("ofs", String.valueOf(commandOfs++));
        body.put("req0__sc", cmd);
        post(BASE + "/bc/bind?" + encode(q), body);
    }

    private int commandOfs;

    private long tokenAt;

    private void refreshToken(String screenId) throws Exception {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("screen_ids", screenId);
        JSONObject s = new JSONObject(post(BASE + "/pairing/get_lounge_token_batch", body))
                .getJSONArray("screens").getJSONObject(0);
        token = s.getString("loungeToken");
        tokenAt = System.currentTimeMillis();
    }

    private void bind() throws Exception {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("app", "web");
        body.put("mdx-version", "3");
        body.put("name", NAME);
        body.put("id", deviceId);
        body.put("device", "REMOTE_CONTROL");
        body.put("capabilities", "que,dsdtr,atp,vsp");
        body.put("magnaKey", "cloudPairedDevice");
        body.put("ui", "false");
        body.put("theme", "cl");
        body.put("loungeIdToken", token);
        sid = null; gsession = null; aid = -1; rid = 1; commandOfs = 0;
        String text = post(BASE + "/bc/bind?RID=1&VER=8&CVER=1&auth_failure_option=send_error", body);
        parseChunks(new BufferedReader(new java.io.StringReader(text)));
        if (sid == null || gsession == null) throw new IOException("bind returned no session");
    }

    static volatile LoungeClient current;

    /** Called when the relay's heartbeat arrives: end the long poll now so the loop can disconnect. */
    static void yieldToRelay() {
        LoungeClient l = current;
        if (l == null) return;
        HttpURLConnection c = l.pollConn;
        if (c != null) c.disconnect();
    }

    /** Leave the session so the TV no longer lists this remote as connected. */
    private void terminate() { terminate(true); }
    private void terminateQuietly() { terminate(false); }

    private void terminate(boolean log) {
        try {
            Map<String, String> q = sessionParams();
            q.put("RID", String.valueOf(++rid));
            q.put("CVER", "1");
            q.put("auth_failure_option", "send_error");
            Map<String, String> body = new LinkedHashMap<>();
            body.put("ui", "");
            body.put("TYPE", "terminate");
            body.put("clientDisconnectReason", "MDX_SESSION_DISCONNECT_REASON_DISCONNECTED_BY_USER");
            post(BASE + "/bc/bind?" + encode(q), body);
            if (log) Status.event("lounge: disconnected from TV (log source active)");
        } catch (Exception e) {
            if (log) Status.event("lounge: terminate failed: " + e.getMessage());
        }
        sid = null;
    }

    private Map<String, String> sessionParams() {
        Map<String, String> q = new LinkedHashMap<>();
        q.put("name", NAME);
        q.put("loungeIdToken", token);
        q.put("SID", sid);
        q.put("AID", String.valueOf(aid));
        q.put("gsessionid", gsession);
        q.put("device", "REMOTE_CONTROL");
        q.put("app", "youtube-desktop");
        q.put("VER", "8");
        q.put("v", "2");
        return q;
    }

    private void poll() throws Exception { poll(5 * 60 * 1000); }

    private void poll(int readTimeoutMs) throws Exception {
        Map<String, String> q = sessionParams();
        q.put("RID", "rpc");
        q.put("CI", "0");
        q.put("TYPE", "xmlhttp");
        HttpURLConnection c = (HttpURLConnection) new URL(BASE + "/bc/bind?" + encode(q)).openConnection();
        pollConn = c;
        c.setConnectTimeout(15000);
        c.setReadTimeout(readTimeoutMs);
        try {
            int code = c.getResponseCode();
            if (code == 400 || code == 404 || code == 410) { sid = null; return; }   // session gone: rebind
            if (code == 401) { sid = null; throw new IOException("token expired"); }
            if (code != 200) throw new IOException("poll HTTP " + code);
            parseChunks(new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8)));
        } finally {
            c.disconnect();
            pollConn = null;
        }
    }

    /** Body is a sequence of "<length>\n<json array of [id, [type, args...]]>" chunks. */
    private void parseChunks(BufferedReader r) throws Exception {
        String line;
        StringBuilder cur = new StringBuilder();
        int remaining = 0;
        while ((line = r.readLine()) != null) {
            if (remaining <= 0) {
                String t = line.trim();
                if (t.matches("\\d+")) { remaining = Integer.parseInt(t); cur.setLength(0); }
                continue;
            }
            cur.append(line);
            remaining -= line.length() + 1;
            if (remaining <= 0) {
                try { handle(new JSONArray(cur.toString())); }
                catch (org.json.JSONException partial) { /* fall through: wait for next chunk header */ }
                remaining = 0;
            }
        }
    }

    private void handle(JSONArray events) throws Exception {
        for (int i = 0; i < events.length(); i++) {
            JSONArray ev = events.getJSONArray(i);
            aid = ev.getLong(0);
            JSONArray body = ev.getJSONArray(1);
            String type = body.getString(0);
            JSONObject args = body.length() > 1 ? body.optJSONObject(1) : null;
            Status.loungeLastEventAt = System.currentTimeMillis();
            if (DEBUG_EVENTS && (type.equals("nowPlaying") || type.equals("onStateChange") || type.startsWith("onAd") || type.equals("adPlaying"))) {
                Status.event("dbg " + type + " v=" + (args == null ? "-" : args.optString("videoId", "-"))
                        + " t=" + (args == null ? "-" : args.optString("currentTime", "-"))
                        + " s=" + (args == null ? "-" : args.optString("state", "-")));
            }
            switch (type) {
                case "c": sid = body.getString(1); break;
                case "S": gsession = body.getString(1); break;
                case "noop": break;
                case "nowPlaying":
                    if (args != null && args.has("videoId")) {
                        currentVideoId = args.getString("videoId");
                        listener.onLoungeVideo(currentVideoId, args.optDouble("currentTime", 0), args.optInt("state", -1));
                    } else {
                        currentVideoId = null;   // nothing playing
                    }
                    break;
                case "onStateChange":
                    if (args != null && currentVideoId != null) {
                        listener.onLoungeVideo(currentVideoId, args.optDouble("currentTime", 0), args.optInt("state", -1));
                    }
                    break;
                case "adPlaying":
                case "onAdStateChange":
                    // A pre-roll ad started: YouTube will not report the video's resume position until it ends.
                    if (currentVideoId != null) listener.onLoungeVideo(currentVideoId, 0, STATE_AD);
                    break;
                case "loungeScreenDisconnected":
                    Status.loungeState = "connected (TV app not running)";
                    break;
                default: break;
            }
        }
    }

    // ---------------- HTTP helpers ----------------

    private static String post(String url, Map<String, String> form) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setDoOutput(true);
        c.setRequestMethod("POST");
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        byte[] data = encode(form).getBytes(StandardCharsets.UTF_8);
        try (OutputStream o = c.getOutputStream()) { o.write(data); }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String text = in == null ? "" : readAll(in);
        c.disconnect();
        if (code != 200) throw new IOException("HTTP " + code + " from " + url.replaceAll("\\?.*", ""));
        return text;
    }

    private static String readAll(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] buf = new char[4096];
            int n;
            while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
        }
        return sb.toString();
    }

    private static String encode(Map<String, String> m) {
        StringBuilder sb = new StringBuilder();
        try {
            for (Map.Entry<String, String> e : m.entrySet()) {
                if (sb.length() > 0) sb.append('&');
                sb.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=')
                  .append(URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), "UTF-8"));
            }
        } catch (java.io.UnsupportedEncodingException ignored) {}
        return sb.toString();
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
