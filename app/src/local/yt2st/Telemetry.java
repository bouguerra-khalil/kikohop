package local.yt2st;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Usage telemetry: metrics (count, gauge, rate, distribution) and logs, with tags, queued on disk
 * and sent in batches to the gateway  (TelemetryConfig.URL, generated at build time; empty = off).
 * The gateway adds install_id to everything and forwards to Datadog.
 *
 * Usage:
 *   Telemetry.count("kikohop.hop", 1, "source:log");
 *   Telemetry.gauge("kikohop.queue_len", 3);
 *   Telemetry.distribution("kikohop.first_frame_ms", 2950, "codec:vp9");
 *   Telemetry.log("warn", "self-adb dropped", Map.of("reason", "eof"), "component:selfadb");
 */
final class Telemetry {
    private static final String PREFS = "telemetry";
    private static final String QUEUE_FILE = "telemetry.q";
    private static final int MAX_QUEUE = 500;           // events kept on disk while offline (oldest dropped)
    private static final int BATCH = 100;               // events per request
    private static final long HEARTBEAT_MS = 15 * 60_000L;
    private static final long FLUSH_MS = 2 * 60_000L;   // queued events go out within ~2 min
    private static final long FIRST_HEARTBEAT_MS = 30_000L;

    private static Context app;
    private static Handler io;
    private static String installId;
    private static final List<String> globalTags = Collections.synchronizedList(new ArrayList<>());

    private Telemetry() {}

    /** Safe to call more than once; later calls are ignored. */
    static synchronized void init(Context ctx) {
        if (app != null) return;
        app = ctx.getApplicationContext();
        HandlerThread t = new HandlerThread("telemetry");
        t.start();
        io = new Handler(t.getLooper());

        SharedPreferences p = prefs();
        installId = deviceId(app);
        boolean firstRun = !p.getBoolean("seen", false);
        if (firstRun) p.edit().putBoolean("seen", true).apply();
        globalTags.add(tag("app_version", BuildInfo.versionName(app)));
        globalTags.add(tag("android", Build.VERSION.RELEASE));
        globalTags.add(tag("model", Build.MODEL));

        int code = BuildInfo.versionCode(app);
        int lastCode = p.getInt("last_version_code", -1);
        if (firstRun) {
            log("info", "installed", null, "event:install");
        } else if (lastCode != code) {
            log("info", "updated", attrs("from_version_code", lastCode), "event:update");
        }
        p.edit().putInt("last_version_code", code).apply();

        io.postDelayed(Telemetry::heartbeat, FIRST_HEARTBEAT_MS);
        io.postDelayed(Telemetry::flushLoop, FLUSH_MS);
    }

    /**
     * Stable per-device id: a hash of ANDROID_ID, which Android scopes to this device + signing key
     * and keeps across app updates, reinstalls and data clears (it changes only on a factory reset).
     */
    private static String deviceId(Context c) {
        try {
            String aid = android.provider.Settings.Secure.getString(c.getContentResolver(),
                    android.provider.Settings.Secure.ANDROID_ID);
            if (aid != null && !aid.isEmpty()) {
                byte[] h = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(("kikohop:" + aid).getBytes(StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < 16; i++) sb.append(String.format("%02x", h[i]));
                return sb.toString();
            }
        } catch (Exception ignored) { }
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String id = p.getString("install_id", null);
        if (id == null) { id = UUID.randomUUID().toString(); p.edit().putString("install_id", id).apply(); }
        return id;
    }

    private static void flushLoop() {
        try { send(); } finally { io.postDelayed(Telemetry::flushLoop, FLUSH_MS); }
    }

    /** On whenever the build carries a gateway URL (no user switch). */
    static boolean enabled() {
        return !TelemetryConfig.URL.isEmpty() && app != null && System.currentTimeMillis() >= refusedUntil;
    }

    /** Set when the gateway refuses this device (install cap reached or blocked): pause for a day. */
    private static volatile long refusedUntil = 0;

    static String installId() { return installId; }

    /** Tag added to every metric and log from now on, e.g. addGlobalTag("user", "kiko"). */
    static void addGlobalTag(String key, String value) { globalTags.add(tag(key, value)); }

    // ---- metrics ----
    static void count(String name, double value, String... tags)        { metric("count", name, value, tags); }
    static void gauge(String name, double value, String... tags)        { metric("gauge", name, value, tags); }
    static void rate(String name, double value, String... tags)         { metric("rate", name, value, tags); }
    static void distribution(String name, double value, String... tags) { metric("distribution", name, value, tags); }

    static void metric(String type, String name, double value, String... tags) {
        if (!enabled()) return;
        try {
            JSONObject m = new JSONObject()
                    .put("k", "m").put("type", type).put("name", name).put("value", value)
                    .put("ts", System.currentTimeMillis() / 1000).put("tags", tagArray(tags));
            enqueue(m);
        } catch (Exception e) { Log.w(Status.TAG, "telemetry metric: " + e); }
    }

    // ---- logs ----
    static void log(String level, String message, Map<String, ?> attrs, String... tags) {
        if (!enabled()) return;
        try {
            JSONObject l = new JSONObject()
                    .put("k", "l").put("level", level).put("message", message)
                    .put("ts", System.currentTimeMillis()).put("tags", tagArray(tags));
            if (attrs != null) l.put("attrs", new JSONObject(attrs));
            enqueue(l);
        } catch (Exception e) { Log.w(Status.TAG, "telemetry log: " + e); }
    }

    /** Sends whatever is queued (in the background). */
    static void flush() { if (io != null) io.post(Telemetry::send); }

    // ---- built-in signal: one heartbeat an hour; screen:on marks an install as actively used ----
    private static void heartbeat() {
        try {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            boolean on = pm != null && pm.isInteractive();
            gauge("kikohop.heartbeat", 1, "screen:" + (on ? "on" : "off"));
            send();
        } finally {
            io.postDelayed(Telemetry::heartbeat, HEARTBEAT_MS);
        }
    }

    // ---- queue (runs on the io thread) ----
    private static void enqueue(JSONObject item) {
        String line = item.toString();
        io.post(() -> {
            try {
                File f = queueFile();
                try (OutputStream o = new FileOutputStream(f, true)) {
                    o.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                }
                if (f.length() > 150_000) trim(f);
            } catch (Exception e) { Log.w(Status.TAG, "telemetry queue: " + e); }
        });
    }

    private static void trim(File f) throws Exception {
        List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
        if (lines.size() > MAX_QUEUE) {
            Files.write(f.toPath(), lines.subList(lines.size() - MAX_QUEUE, lines.size()), StandardCharsets.UTF_8);
        }
    }

    private static void send() {
        if (!enabled()) return;
        File f = queueFile();
        if (!f.exists() || f.length() == 0) return;
        try {
            List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
            while (!lines.isEmpty()) {
                List<String> batch = lines.subList(0, Math.min(BATCH, lines.size()));
                JSONArray metrics = new JSONArray(), logs = new JSONArray();
                for (String s : batch) {
                    try {
                        JSONObject o = new JSONObject(s);
                        String kind = (String) o.remove("k");
                        if ("m".equals(kind)) metrics.put(o); else logs.put(o);
                    } catch (Exception ignored) { }  // corrupt line: drop it
                }
                JSONObject body = new JSONObject()
                        .put("install_id", installId)
                        .put("tags", new JSONArray(new ArrayList<>(globalTags)))
                        .put("metrics", metrics).put("logs", logs);
                int code = post(body.toString());
                if (code == 403) {
                    Log.i(Status.TAG, "telemetry: refused by gateway, pausing 24 h");
                    refusedUntil = System.currentTimeMillis() + 24 * 60 * 60_000L;
                    lines.clear();
                    break;
                }
                boolean retry = code < 0 || code == 429 || code >= 500;
                if (retry) {
                    Log.i(Status.TAG, "telemetry: send failed (" + code + "), will retry");
                    break;
                }
                batch.clear();   // sent, or rejected for good (4xx): drop
            }
            Files.write(f.toPath(), lines, StandardCharsets.UTF_8);
        } catch (Exception e) {
            Log.w(Status.TAG, "telemetry send: " + e);
        }
    }

    private static int post(String json) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(TelemetryConfig.URL).openConnection();
            c.setConnectTimeout(10_000);
            c.setReadTimeout(15_000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("x-kh-key", TelemetryConfig.KEY);
            try (OutputStream o = c.getOutputStream()) { o.write(json.getBytes(StandardCharsets.UTF_8)); }
            return c.getResponseCode();
        } catch (Exception e) {
            return -1;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ---- helpers ----
    private static SharedPreferences prefs() { return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    private static File queueFile() { return new File(app.getFilesDir(), QUEUE_FILE); }

    private static JSONArray tagArray(String[] tags) {
        JSONArray a = new JSONArray();
        if (tags != null) for (String t : tags) if (t != null) a.put(t);
        return a;
    }

    /** key:value with the value reduced to characters Datadog tags accept. */
    static String tag(String key, Object value) {
        String v = String.valueOf(value).trim().toLowerCase().replaceAll("[^a-z0-9_.\\-/:]", "_");
        return key + ":" + (v.isEmpty() ? "unknown" : v);
    }

    private static Map<String, Object> attrs(String k, Object v) {
        return Collections.singletonMap(k, v);
    }

    /** Package version lookups, kept here so Telemetry has no other dependencies. */
    private static final class BuildInfo {
        static String versionName(Context c) {
            try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName; }
            catch (Exception e) { return "unknown"; }
        }
        @SuppressWarnings("deprecation")
        static int versionCode(Context c) {
            try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionCode; }
            catch (Exception e) { return -1; }
        }
    }
}
