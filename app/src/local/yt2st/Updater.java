package local.yt2st;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;

/**
 * In-app updates from the GitHub releases of KikoHop.
 *   check:   GET the "latest release" API, compare tag_name (v2.1) with the installed versionName.
 *   install: download the KikoHop.apk asset into app storage, verify it (same package, not older,
 *            same signing certificate as the installed app), then install it with PackageInstaller.
 * Automatic checks: ~60 s after the service starts, then at most every 12 h. Never shows dialogs by
 * itself; an available update appears on the status screen and as one event-log line.
 *
 * Testing without publishing a release (shell only: the receiver needs android.permission.DUMP):
 *   adb shell am broadcast -p local.yt2st -a local.yt2st.UPDATE_DEBUG --es installed_version 1.9
 *   adb shell am broadcast -p local.yt2st -a local.yt2st.UPDATE_DEBUG --es api_url https://api.github.com/repos/OWNER/REPO/releases/tags/vX
 *   adb shell am broadcast -p local.yt2st -a local.yt2st.UPDATE_DEBUG --ez clear true
 * Also (LogAccessGuard): --el guard_cooldown_s 60 shortens the 30 min prompt cool-down (0 = default).
 * Overrides live in memory only (gone after the app restarts, e.g. after an install).
 */
public final class Updater {
    static final String API = "https://api.github.com/repos/bouguerra-khalil/kikohop/releases/latest";
    static final String ASSET = "KikoHop.apk";

    private static final long FIRST_CHECK_MS = 60_000;          // after service start (network may be slow at boot)
    private static final long TICK_MS = 60 * 60_000;            // how often the auto-check timer wakes up
    private static final long INTERVAL_MS = 12 * 3600_000L;     // at most one successful auto-check per 12 h
    private static final long AUTO_INTERVAL_MS = 6 * 3600_000L; // with auto-update on: every 6 h
    private static final long AUTO_TICK_MS = 60_000;            // auto-install waits for a quiet moment, checked every minute
    private static final long QUIET_AFTER_HOP_MS = 120_000;     // no auto-install within 2 min of a hop
    private static final long RETRY_MS = 60 * 60_000;           // after a failed auto-check
    static final String ACTION_STATUS = "local.yt2st.UPDATE_STATUS";

    // ---- shared state (read by the status screen) ----
    static volatile String latestVersion, latestTitle, latestNotes, latestUrl;
    /** Non-null while checking/downloading/installing, or the last failure. Shown on the screen. */
    static volatile String progress;
    static volatile long lastCheckAt;
    static volatile boolean installAfterPermission;
    private static volatile boolean busy, loaded;
    private static long lastAttemptAt;

    // ---- debug overrides (memory only) ----
    static volatile String debugInstalledVersion, debugApiUrl;

    private Updater() {}

    // ---------------- versions ----------------

    static String installedVersion(Context c) {
        String d = debugInstalledVersion;
        if (d != null) return d;
        try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName; }
        catch (Exception e) { return "0"; }
    }

    static String clean(String tag) {
        if (tag == null) return "";
        tag = tag.trim();
        return tag.startsWith("v") || tag.startsWith("V") ? tag.substring(1) : tag;
    }

    /** Compares dotted version numbers ("2.10" > "2.9"); non-digit suffixes are ignored. */
    static int compare(String a, String b) {
        String[] x = clean(a).split("\\."), y = clean(b).split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long p = i < x.length ? leadingNumber(x[i]) : 0, q = i < y.length ? leadingNumber(y[i]) : 0;
            if (p != q) return p < q ? -1 : 1;
        }
        return 0;
    }

    private static long leadingNumber(String s) {
        int n = 0;
        while (n < s.length() && n < 9 && Character.isDigit(s.charAt(n))) n++;
        return n == 0 ? 0 : Long.parseLong(s.substring(0, n));
    }

    static boolean updateAvailable(Context c) {
        load(c);
        String v = latestVersion;
        return v != null && latestUrl != null && compare(v, installedVersion(c)) > 0;
    }

    // ---------------- persistence ----------------

    private static SharedPreferences prefs(Context c) { return Status.prefs(c); }

    private static synchronized void load(Context c) {
        if (loaded) return;
        loaded = true;
        SharedPreferences p = prefs(c);
        latestVersion = p.getString("updLatest", null);
        latestTitle = p.getString("updTitle", null);
        latestNotes = p.getString("updNotes", null);
        latestUrl = p.getString("updUrl", null);
        lastCheckAt = p.getLong("updLastCheck", 0);
    }

    // ---------------- automatic checks (started by the service) ----------------

    private static Runnable autoTick;

    static void startAutoChecks(Context ctx, Handler h) {
        Context c = ctx.getApplicationContext();
        load(c);
        afterRestart(c);
        stopAutoChecks(h);
        autoTick = new Runnable() {
            @Override public void run() {
                maybeCheck(c);
                maybeAutoInstall(c);
                h.postDelayed(this, Status.autoUpdate(c) ? AUTO_TICK_MS : TICK_MS);
            }
        };
        h.postDelayed(autoTick, FIRST_CHECK_MS);
    }

    static void stopAutoChecks(Handler h) {
        if (autoTick != null) h.removeCallbacks(autoTick);
        autoTick = null;
    }

    /** Checks if the last successful check is 12 h old (and no failed attempt in the last hour). */
    static void maybeCheck(Context ctx) {
        Context c = ctx.getApplicationContext();
        load(c);
        long now = System.currentTimeMillis();
        long interval = Status.autoUpdate(c) ? AUTO_INTERVAL_MS : INTERVAL_MS;
        if (now - lastCheckAt < interval || now - lastAttemptAt < RETRY_MS) return;
        checkNow(c, false);
    }

    /** The app was just updated by us: log it once and clean up. */
    private static void afterRestart(Context c) {
        SharedPreferences p = prefs(c);
        String v = p.getString("updInstalling", null);
        if (v == null) return;
        p.edit().remove("updInstalling").apply();
        if (compare(v, installedVersion(c)) == 0) Status.event("update: now running KikoHop " + clean(v));
        deleteDownloads(c);
    }

    // ---------------- check ----------------

    static void checkNow(Context ctx, boolean manual) {
        Context c = ctx.getApplicationContext();
        load(c);
        synchronized (Updater.class) {
            if (busy) return;
            busy = true;
        }
        lastAttemptAt = System.currentTimeMillis();
        progress = "Checking…";
        new Thread(() -> {
            try {
                check(c, manual);
                progress = null;
            } catch (Exception e) {
                progress = "Check failed: " + msg(e);
                if (manual) Status.event("update: check failed: " + msg(e));
            } finally {
                busy = false;
            }
        }, "kikohop-update-check").start();
    }

    private static void check(Context c, boolean manual) throws Exception {
        String api = debugApiUrl != null ? debugApiUrl : API;
        HttpURLConnection conn = open(api, "application/vnd.github+json", c);
        String json;
        try (InputStream in = conn.getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
                if (bo.size() > 2_000_000) throw new IOException("response too large");
            }
            json = bo.toString("UTF-8");
        } finally {
            conn.disconnect();
        }
        JSONObject o = new JSONObject(json);
        String tag = o.optString("tag_name", "");
        if (tag.isEmpty()) throw new IOException("no tag_name in the release");
        String url = null;
        JSONArray assets = o.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length() && url == null; i++) {
                JSONObject a = assets.getJSONObject(i);
                if (ASSET.equals(a.optString("name"))) url = a.optString("browser_download_url", null);
            }
            for (int i = 0; i < assets.length() && url == null; i++) {
                JSONObject a = assets.getJSONObject(i);
                if (a.optString("name").toLowerCase(java.util.Locale.US).endsWith(".apk")) url = a.optString("browser_download_url", null);
            }
        }
        String version = clean(tag);
        String title = o.optString("name", "");
        String body = o.optString("body", "");
        latestVersion = version;
        latestTitle = title.isEmpty() ? "KikoHop " + version : title;
        latestNotes = firstLine(body);
        latestUrl = url;
        lastCheckAt = System.currentTimeMillis();
        SharedPreferences p = prefs(c);
        p.edit().putString("updLatest", version).putString("updTitle", latestTitle)
                .putString("updNotes", latestNotes).putString("updUrl", url)
                .putLong("updLastCheck", lastCheckAt).apply();

        String installed = installedVersion(c);
        if (compare(version, installed) > 0) {
            if (url == null) {
                Status.event("update: " + version + " is out but has no APK attached");
            } else if (manual || !version.equals(p.getString("updNotified", ""))) {
                p.edit().putString("updNotified", version).apply();
                Status.event("update: " + latestTitle + " available (installed " + installed + ")"
                        + (latestNotes.isEmpty() ? "" : " — " + latestNotes));
            }
        } else if (manual) {
            Status.event("update: " + clean(installed) + " is up to date (latest release " + version + ")");
        }
    }

    private static String firstLine(String body) {
        for (String l : body.split("\n")) {
            if (l.trim().startsWith("#")) continue;            // skip markdown headings
            l = l.replaceAll("^[*\\-\\s]+", "").replace("**", "").trim();
            if (!l.isEmpty()) return l.length() > 110 ? l.substring(0, 107) + "…" : l;
        }
        return "";
    }

    // ---------------- install ----------------

    /** "Install" pressed on the status screen. */
    static void install(Activity a) {
        Context c = a.getApplicationContext();
        if (busy) return;
        if (!updateAvailable(c)) { checkNow(c, true); return; }
        PackageManager pm = c.getPackageManager();
        if (!pm.canRequestPackageInstalls() && !installAfterPermission) {
            // One-time: Android only lets KikoHop install after "Install unknown apps" is allowed for it.
            installAfterPermission = true;
            progress = "Allow \"Install unknown apps\" for KikoHop, then come back";
            Status.event("update: allow KikoHop under \"Install unknown apps\" (Settings › Apps › Security & restrictions), then press Back");
            if (openUnknownSourcesSettings(a)) return;
            // No settings screen found: carry on; Android's installer explains how to allow it.
        }
        installAfterPermission = false;
        installCore(c, false);
    }

    // ---------------- automatic install ----------------

    /** Set while an automatic install is running: a confirmation screen is then NOT popped up. */
    static volatile boolean autoInstalling;
    private static String autoFailedVersion;
    private static boolean permissionHintShown;

    /**
     * Auto-update: installs a pending update by itself at a quiet moment — not while SmartTube plays,
     * not within 2 min of a hop, not while KikoHop's hopping screen is up. Android 12+ installs it
     * silently because KikoHop is the installer of record; if Android still wants a confirmation,
     * KikoHop does not pop it up and leaves the "Install" button on its screen instead.
     */
    static void maybeAutoInstall(Context c) {
        if (!Status.autoUpdate(c) || busy || !updateAvailable(c) || latestUrl == null) return;
        if (latestVersion.equals(autoFailedVersion)) return;                 // tried once; wait for manual Install
        if (!c.getPackageManager().canRequestPackageInstalls()) {
            if (!permissionHintShown) {
                permissionHintShown = true;
                Status.event("update: auto-update needs \"Install unknown apps\" for KikoHop (press Install once)");
            }
            return;
        }
        if (!quietMoment(c)) return;
        Status.event("update: installing " + latestVersion + " automatically");
        autoInstalling = true;
        installCore(c, true);
    }

    private static boolean quietMoment(Context c) {
        if (System.currentTimeMillis() - Status.lastRedirectAt < QUIET_AFTER_HOP_MS) return false;
        String fg = Status.foregroundPkg;
        for (String p : RedirectService.SMARTTUBE_PKGS) if (p.equals(fg)) return false;
        android.media.session.MediaController mc = MediaListener.smartTube(c);
        if (mc != null && MediaListener.isPlaying(mc)) return false;           // playing in the background
        if (c.getPackageName().equals(fg)) return false;                       // user is on KikoHop's screen
        return true;
    }

    private static void installCore(Context c, boolean auto) {
        synchronized (Updater.class) {
            if (busy) return;
            busy = true;
        }
        String version = latestVersion, url = latestUrl;
        new Thread(() -> {
            try {
                Status.event("update: downloading " + version + "…");
                File f = download(c, url);
                String got = verify(c, f);
                Status.event("update: downloaded " + (f.length() / 1024) + " KB, signature OK (" + got + "); installing…");
                progress = "Installing…";
                commit(c, f, got);
            } catch (Exception e) {
                progress = "Update failed: " + msg(e);
                Status.event("update: failed: " + msg(e));
                if (auto) { autoFailedVersion = version; autoInstalling = false; }
                deleteDownloads(c);
            } finally {
                busy = false;
            }
        }, "kikohop-update-install").start();
    }

    /** Back on the status screen after the "Install unknown apps" settings page. */
    static void onScreenResumed(Activity a) {
        if (!installAfterPermission) return;
        if (a.getPackageManager().canRequestPackageInstalls()) {
            Status.event("update: \"Install unknown apps\" allowed");
            install(a);
        } else {
            installAfterPermission = false;
            progress = "Not allowed to install apps — press again to retry";
        }
    }

    private static boolean openUnknownSourcesSettings(Activity a) {
        Intent[] tries = {
                new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName())),
                new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES),
                new Intent(Settings.ACTION_SECURITY_SETTINGS)};
        for (Intent i : tries) {
            try {
                if (i.resolveActivity(a.getPackageManager()) == null) continue;
                a.startActivity(i);
                return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    private static File download(Context c, String url) throws IOException {
        File dir = new File(c.getFilesDir(), "update");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        File part = new File(dir, ASSET + ".part"), out = new File(dir, ASSET);
        out.delete();
        HttpURLConnection conn = open(url, "application/octet-stream", c);
        long total = conn.getContentLengthLong(), done = 0;
        int lastPct = -1;
        try (InputStream in = conn.getInputStream(); OutputStream os = new FileOutputStream(part)) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                done += n;
                if (done > 100_000_000) throw new IOException("download too large");
                int pct = total > 0 ? (int) (done * 100 / total) : -1;
                if (pct != lastPct) { lastPct = pct; progress = pct >= 0 ? "Downloading " + pct + "%" : "Downloading " + (done / 1024) + " KB"; }
            }
        } finally {
            conn.disconnect();
        }
        if (done == 0) throw new IOException("empty download");
        if (total > 0 && done != total) throw new IOException("incomplete download (" + done + " of " + total + " bytes)");
        if (!part.renameTo(out)) throw new IOException("cannot save the download");
        return out;
    }

    /** Refuses anything but a same-key, same-package, not-older KikoHop APK. Returns its versionName. */
    @SuppressWarnings("deprecation")
    private static String verify(Context c, File f) throws Exception {
        PackageManager pm = c.getPackageManager();
        int flags = PackageManager.GET_SIGNATURES | (Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : 0);
        PackageInfo apk = pm.getPackageArchiveInfo(f.getAbsolutePath(), flags);
        if (apk == null) throw new IOException("the download is not a valid APK");
        if (!c.getPackageName().equals(apk.packageName)) throw new IOException("the APK is " + apk.packageName + ", not KikoHop");
        PackageInfo cur = pm.getPackageInfo(c.getPackageName(), flags);
        if (versionCode(apk) < versionCode(cur))
            throw new IOException("the APK (" + apk.versionName + ") is older than the installed app");
        Set<String> want = certs(cur), got = certs(apk);
        if (want.isEmpty() || got.isEmpty()) throw new IOException("could not read the APK signature");
        if (!got.containsAll(want)) throw new IOException("the APK is signed with a different key — refusing to install");
        return apk.versionName;
    }

    @SuppressWarnings("deprecation")
    private static long versionCode(PackageInfo p) {
        return Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode;
    }

    @SuppressWarnings("deprecation")
    private static Set<String> certs(PackageInfo p) throws Exception {
        Signature[] sigs = null;
        if (Build.VERSION.SDK_INT >= 28 && p.signingInfo != null) {
            sigs = p.signingInfo.hasMultipleSigners() ? p.signingInfo.getApkContentsSigners()
                    : p.signingInfo.getSigningCertificateHistory();
        }
        if (sigs == null || sigs.length == 0) sigs = p.signatures;
        Set<String> out = new HashSet<>();
        if (sigs == null) return out;
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (Signature s : sigs) {
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest(s.toByteArray())) sb.append(String.format("%02x", b));
            out.add(sb.toString());
        }
        return out;
    }

    private static void commit(Context c, File f, String version) throws IOException {
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        sp.setAppPackageName(c.getPackageName());
        sp.setSize(f.length());
        // Android 12+: an app updating itself may skip the confirmation (with UPDATE_PACKAGES_WITHOUT_USER_ACTION).
        if (Build.VERSION.SDK_INT >= 31) sp.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int id = pi.createSession(sp);
        PackageInstaller.Session s = pi.openSession(id);
        try {
            try (OutputStream out = s.openWrite("base.apk", 0, f.length()); InputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                s.fsync(out);
            }
            Intent cb = new Intent(c, InstallReceiver.class).setAction(ACTION_STATUS);
            int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pend = PendingIntent.getBroadcast(c, id, cb, fl);
            // Installing ourselves kills this process; the next start reports the result (afterRestart).
            prefs(c).edit().putString("updInstalling", version).commit();
            s.commit(pend.getIntentSender());
        } catch (IOException | RuntimeException e) {
            prefs(c).edit().remove("updInstalling").apply();
            try { s.abandon(); } catch (Exception ignored) {}
            throw e;
        } finally {
            s.close();
        }
    }

    private static void deleteDownloads(Context c) {
        File dir = new File(c.getFilesDir(), "update");
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) f.delete();
    }

    // ---------------- http ----------------

    /** GET with redirects followed by hand (GitHub sends assets to another host); https only. */
    private static HttpURLConnection open(String url, String accept, Context c) throws IOException {
        for (int hop = 0; hop < 6; hop++) {
            if (!url.startsWith("https://")) throw new IOException("refusing non-https URL");
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(30_000);
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("User-Agent", "KikoHop/" + clean(installedVersion(c)));
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null) throw new IOException("redirect without Location");
                url = new URL(new URL(url), loc).toString();
                continue;
            }
            if (code != 200) {
                conn.disconnect();
                throw new IOException("HTTP " + code + (code == 403 || code == 429 ? " (GitHub rate limit; try later)" : ""));
            }
            return conn;
        }
        throw new IOException("too many redirects");
    }

    private static String msg(Exception e) {
        String m = e.getMessage();
        if (e instanceof java.net.UnknownHostException) return "no network";
        if (e instanceof java.net.SocketTimeoutException) return "network timeout";
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    // ---------------- receivers ----------------

    /** Result of a PackageInstaller session (not exported; the system sends it through our PendingIntent). */
    public static final class InstallReceiver extends BroadcastReceiver {
        @SuppressWarnings("deprecation")
        @Override public void onReceive(Context c, Intent i) {
            int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm == null) { progress = "Install failed: no confirmation screen"; return; }
                if (autoInstalling) {
                    autoInstalling = false;
                    autoFailedVersion = latestVersion;
                    progress = "Android wants a confirmation — press Install";
                    Status.event("update: Android asked to confirm; not interrupting you — press Install in KikoHop");
                    return;
                }
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    c.startActivity(confirm);
                    progress = "Confirm the install on screen";
                    Status.event("update: confirm the install on screen");
                } catch (Exception e) {
                    progress = "Install failed: " + msg(e);
                    Status.event("update: could not show the install confirmation: " + msg(e));
                }
            } else if (st == PackageInstaller.STATUS_SUCCESS) {
                progress = "Installed";
                Status.event("update: installed");
                deleteDownloads(c);
            } else {
                String m = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                progress = st == PackageInstaller.STATUS_FAILURE_ABORTED ? "Install cancelled" : "Install failed: " + (m == null ? "status " + st : m);
                if (autoInstalling) { autoInstalling = false; autoFailedVersion = latestVersion; }
                Status.event("update: " + progress.toLowerCase(java.util.Locale.US));
                prefs(c).edit().remove("updInstalling").apply();
                deleteDownloads(c);
            }
        }
    }

    /** Test hook over adb (protected by android.permission.DUMP: only shell/system can send). */
    public static final class DebugReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) {
            if (i.getBooleanExtra("clear", false)) { debugInstalledVersion = null; debugApiUrl = null; }
            if (i.hasExtra("installed_version")) debugInstalledVersion = emptyToNull(i.getStringExtra("installed_version"));
            if (i.hasExtra("api_url")) debugApiUrl = emptyToNull(i.getStringExtra("api_url"));
            if (i.hasExtra("guard_cooldown_s")) {
                long s = i.getLongExtra("guard_cooldown_s", 0);
                LogAccessGuard.coolDownMs = s <= 0 ? LogAccessGuard.COOL_DOWN_MS : Math.max(10, s) * 1000;
                Status.event("guard debug: prompt cool-down " + LogAccessGuard.coolDownMs / 1000 + " s");
                if (!i.hasExtra("check")) return;
            }
            Status.event("update debug: installed=" + (debugInstalledVersion == null ? "(real)" : debugInstalledVersion)
                    + " api=" + (debugApiUrl == null ? "(default)" : debugApiUrl));
            if (i.getBooleanExtra("check", true)) checkNow(c, true);
        }

        private static String emptyToNull(String s) { return s == null || s.trim().isEmpty() ? null : s.trim(); }
    }
}
