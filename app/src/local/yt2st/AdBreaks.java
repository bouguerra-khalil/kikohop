package local.yt2st;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStreamReader;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * "Count YouTube ad breaks": after a hop, asks YouTube (no account, no cookies) which ad breaks the
 * hopped video announces, and adds them to {@link Stats}.
 *
 * What YouTube actually returns without an account (checked 2026-12-14 from a French IP):
 *  - InnerTube /youtubei/v1/player (WEB, MWEB, TVHTML5, ANDROID_VR, ...): "The page needs to be
 *    reloaded" or "Sign in to confirm you're not a bot", never any ad fields. Not usable.
 *  - The watch page (www.youtube.com/watch?v=ID) embeds ytInitialPlayerResponse. For monetized videos
 *    it holds exactly one adPlacement, kind AD_PLACEMENT_KIND_START (pre-roll slot, renderer
 *    clientForecastingAdRenderer); videos without ads have none. Mid-rolls are never announced there,
 *    even for 2-hour videos (YouTube requests them later during playback), so the count is in
 *    practice "pre-roll slots" — a lower bound for the breaks YouTube would have played.
 * MILLISECONDS / END placements, playerAds and adSlots are still counted if YouTube ever sends them.
 *
 * Limits: one request per hop, 8 s after the hop (so it does not compete with SmartTube's first
 * buffering), on one background thread, short timeouts, no retries. Results are cached per video ID
 * for the day. After a network error it pauses for 2 minutes; after a consent page / bot check for an
 * hour. Hops not checked stay "unchecked" in the stats (shown with the ≈ estimate).
 */
final class AdBreaks {

    /** Off by default: only pre-roll slots are visible without an account (see class comment). */
    static final boolean DEFAULT_ON = false;
    private static final String PREF = "countAdBreaks";

    static boolean enabled(Context c) { return Status.prefs(c).getBoolean(PREF, DEFAULT_ON); }
    static void setEnabled(Context c, boolean on) { Status.prefs(c).edit().putBoolean(PREF, on).apply(); }

    private static final long DELAY_MS = 8_000;
    private static final int CONNECT_MS = 4_000, READ_MS = 6_000;
    private static final long TOTAL_MS = 15_000;
    private static final int MAX_CHARS = 3_000_000;
    private static final long NET_PAUSE_MS = 120_000, BLOCKED_PAUSE_MS = 3_600_000;
    private static final int MAX_QUEUED = 3;
    private static final String MARKER = "var ytInitialPlayerResponse = ";
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static Handler bg;
    private static final AtomicInteger queued = new AtomicInteger();
    private static volatile long pausedUntil;   // elapsedRealtime

    /** Called on every successful hop (main thread). Never blocks. */
    static void onHop(Context c, String id) {
        if (!enabled(c)) return;
        if (queued.incrementAndGet() > MAX_QUEUED) { queued.decrementAndGet(); return; }   // leave it unchecked
        Context app = c.getApplicationContext();
        handler().postDelayed(() -> {
            try { check(app, id); } finally { queued.decrementAndGet(); }
        }, DELAY_MS);
    }

    private static synchronized Handler handler() {
        if (bg == null) {
            HandlerThread t = new HandlerThread("KikoHop-adbreaks");
            t.start();
            bg = new Handler(t.getLooper());
        }
        return bg;
    }

    /** Background thread. */
    private static void check(Context c, String id) {
        if (!enabled(c)) return;   // switched off while queued
        int cached = cacheGet(c, id);
        if (cached >= 0) {
            Stats.recordAdBreaks(c, cached);
            Status.event("ads " + id + ": " + describe(cached) + " (cached)");
            return;
        }
        if (SystemClock.elapsedRealtime() < pausedUntil) return;   // paused after an error: unchecked
        try {
            int breaks = fetch(id);
            if (breaks < 0) return;
            cachePut(c, id, breaks);
            Stats.recordAdBreaks(c, breaks);
            Status.event("ads " + id + ": " + describe(breaks));
        } catch (Blocked b) {
            pausedUntil = SystemClock.elapsedRealtime() + BLOCKED_PAUSE_MS;
            Status.event("ads " + id + ": not checked (" + b.getMessage() + "); pausing 1 h");
        } catch (Exception e) {
            pausedUntil = SystemClock.elapsedRealtime() + NET_PAUSE_MS;
            Status.event("ads " + id + ": not checked (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static String describe(int n) {
        return n == 0 ? "no ad break announced" : n == 1 ? "1 ad break" : n + " ad breaks";
    }

    private static final class Blocked extends Exception { Blocked(String m) { super(m); } }

    /** Number of ad breaks, or -1 if this video could not be judged (age-restricted, unavailable, ...). */
    private static int fetch(String id) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + TOTAL_MS;
        HttpURLConnection conn = (HttpURLConnection) new URL(
                "https://www.youtube.com/watch?v=" + id + "&hl=en").openConnection();
        try {
            conn.setInstanceFollowRedirects(false);   // a redirect means a consent page: treat as blocked
            conn.setConnectTimeout(CONNECT_MS);
            conn.setReadTimeout(READ_MS);
            conn.setUseCaches(false);
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Accept-Language", "en");
            int code = conn.getResponseCode();
            if (code / 100 == 3) throw new Blocked("YouTube redirected to " + host(conn.getHeaderField("Location")));
            if (code == 429) throw new Blocked("HTTP 429");
            if (code != 200) throw new java.io.IOException("HTTP " + code);
            String json = readPlayerResponse(conn, deadline);
            if (json == null) throw new java.io.IOException("no player response");
            JSONObject pr = new JSONObject(json);
            JSONObject ps = pr.optJSONObject("playabilityStatus");
            String status = ps == null ? "" : ps.optString("status");
            if (!"OK".equals(status)) {
                String reason = ps == null ? "" : ps.optString("reason");
                if (reason.contains("bot")) throw new Blocked("bot check");
                Status.event("ads " + id + ": not checked (" + status + ")");
                return -1;
            }
            return count(pr);
        } finally {
            conn.disconnect();
        }
    }

    static int count(JSONObject pr) {
        int n = 0;
        JSONArray ap = pr.optJSONArray("adPlacements");
        if (ap != null) for (int i = 0; i < ap.length(); i++) {
            JSONObject r = ap.optJSONObject(i);
            r = r == null ? null : r.optJSONObject("adPlacementRenderer");
            r = r == null ? null : r.optJSONObject("config");
            r = r == null ? null : r.optJSONObject("adPlacementConfig");
            String kind = r == null ? "" : r.optString("kind");
            if (kind.equals("AD_PLACEMENT_KIND_START") || kind.equals("AD_PLACEMENT_KIND_MILLISECONDS")
                    || kind.equals("AD_PLACEMENT_KIND_END")) n++;
        }
        if (n > 0) return n;
        JSONArray slots = pr.optJSONArray("adSlots");
        if (slots != null && slots.length() > 0) return slots.length();
        JSONArray pa = pr.optJSONArray("playerAds");
        return pa != null && pa.length() > 0 ? 1 : 0;
    }

    /** Streams the page and returns the ytInitialPlayerResponse JSON object; stops reading right after it. */
    private static String readPlayerResponse(HttpURLConnection conn, long deadline) throws Exception {
        StringBuilder sb = new StringBuilder(1 << 16);
        char[] buf = new char[16384];
        int start = -1, scan = 0, depth = 0;
        boolean inStr = false, esc = false;
        try (Reader r = new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8)) {
            int k;
            while ((k = r.read(buf)) > 0) {
                if (SystemClock.elapsedRealtime() > deadline) throw new java.io.IOException("too slow");
                sb.append(buf, 0, k);
                if (start < 0) {
                    int m = sb.indexOf(MARKER, Math.max(0, sb.length() - k - MARKER.length()));
                    if (m < 0) {
                        if (sb.length() > MAX_CHARS) return null;
                        continue;
                    }
                    start = m + MARKER.length();
                    if (start >= sb.length() || sb.charAt(start) != '{') {
                        // "= null;" (some page variants): give up rather than guess
                        if (start < sb.length()) return null;
                        start = -1;
                        continue;
                    }
                    scan = start;
                }
                for (; scan < sb.length(); scan++) {
                    char ch = sb.charAt(scan);
                    if (inStr) {
                        if (esc) esc = false;
                        else if (ch == '\\') esc = true;
                        else if (ch == '"') inStr = false;
                    } else if (ch == '"') inStr = true;
                    else if (ch == '{') depth++;
                    else if (ch == '}' && --depth == 0) return sb.substring(start, scan + 1);
                }
                if (sb.length() > MAX_CHARS) return null;
            }
        }
        return null;
    }

    private static String host(String url) {
        if (url == null) return "?";
        try { return new URL(url).getHost(); } catch (Exception e) { return "?"; }
    }

    // ---------------- per-day cache: "adCache" = "id=n;id=n", reset when "adCacheDay" changes ----------------

    private static synchronized int cacheGet(Context c, String id) {
        SharedPreferences p = Status.prefs(c);
        if (p.getInt("adCacheDay", 0) != Stats.localDay()) return -1;
        for (String e : p.getString("adCache", "").split(";")) {
            if (e.startsWith(id + "=")) {
                try { return Integer.parseInt(e.substring(id.length() + 1)); } catch (NumberFormatException ignored) {}
            }
        }
        return -1;
    }

    private static synchronized void cachePut(Context c, String id, int n) {
        SharedPreferences p = Status.prefs(c);
        int day = Stats.localDay();
        String cur = p.getInt("adCacheDay", 0) == day ? p.getString("adCache", "") : "";
        if (cur.split(";").length > 300) cur = "";
        p.edit().putInt("adCacheDay", day).putString("adCache", (cur.isEmpty() ? "" : cur + ";") + id + "=" + n).apply();
    }

    private AdBreaks() {}
}
