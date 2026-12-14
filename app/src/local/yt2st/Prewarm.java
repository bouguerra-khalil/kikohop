package local.yt2st;

import android.content.ContentProviderClient;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.net.Uri;
import android.os.Handler;
import android.os.SystemClock;

/**
 * "Pre-warm SmartTube": starts SmartTube's app process in the background, without any activity, so
 * the first hop does not pay for a cold process start.
 *
 * Route: SmartTube's exported search ContentProvider (leanbackassistant VideoContentProvider,
 * android:exported="true", no permission; authority = the package name for stable/beta builds).
 * Acquiring a client makes Android start SmartTube's process (Application.onCreate + the provider's
 * onCreate, which only initialises preferences) and nothing is shown or focused. The client is
 * released at once, so SmartTube's process is left as an ordinary cached process: KikoHop does not
 * pin it in memory, and Android may still reclaim it later. That is why it is warmed again when
 * YouTube comes to the front (at most every REWARM_MIN_MS).
 *
 * The exported broadcast receivers were not used: they would start SmartTube's remote-control
 * service and channel updates (side effects), and the meaningful actions are system-protected.
 */
final class Prewarm {

    static boolean enabled(Context c) { return Status.prefs(c).getBoolean("prewarm", true); }
    static void setEnabled(Context c, boolean on) { Status.prefs(c).edit().putBoolean("prewarm", on).apply(); }

    /** Delay after the service starts (boot is busy; the log-access screen opens at ~20 s). */
    private static final long START_DELAY_MS = 12_000;
    /** Minimum time between two warm-ups triggered by YouTube coming to the front. */
    private static final long REWARM_MIN_MS = 20_000;   // a warm-up costs ~10 ms when SmartTube already runs
    /** Warm-ups slower than this had to start SmartTube's process; quicker ones found it running. */
    private static final long COLD_MS = 250;

    private static volatile long lastWarmAt;
    private static volatile boolean warnedMissing;

    /** Called once from RedirectService.onServiceConnected. */
    static void afterServiceStart(Context c, Handler h) {
        h.postDelayed(() -> warm(c, "after start"), START_DELAY_MS);
    }

    /** Called when YouTube is the foreground app: a hop may follow soon. */
    static void onYouTubeInFront(Context c) {
        if (lastWarmAt != 0 && SystemClock.elapsedRealtime() - lastWarmAt < REWARM_MIN_MS) return;
        warm(c, "YouTube opened");
    }

    private static void warm(Context c, String why) {
        if (!enabled(c)) return;
        lastWarmAt = SystemClock.elapsedRealtime();
        Context app = c.getApplicationContext();
        Thread t = new Thread(() -> warmNow(app, why), "kikohop-prewarm");
        t.setDaemon(true);
        t.start();
    }

    private static void warmNow(Context c, String why) {
        String[] target = findProvider(c);
        if (target == null) {
            if (!warnedMissing) { warnedMissing = true; Status.event("pre-warm: SmartTube not installed"); }
            return;
        }
        String auth = target[1];
        long t0 = SystemClock.elapsedRealtime();
        ContentProviderClient cl = null;
        try {
            cl = c.getContentResolver().acquireUnstableContentProviderClient(auth);
            if (cl == null) { Status.event("pre-warm: SmartTube's provider not found (" + auth + ")"); return; }
            try { cl.getType(Uri.parse("content://" + auth + "/")); } catch (Exception ignored) {}
            long ms = SystemClock.elapsedRealtime() - t0;
            if (ms >= COLD_MS || "after start".equals(why)) {
                Status.event("pre-warm: SmartTube " + (ms >= COLD_MS ? "started in the background" : "already running")
                        + " (" + ms + " ms, " + why + ")");
            }
        } catch (Exception e) {
            Status.event("pre-warm failed: " + e.getMessage());
        } finally {
            if (cl != null) try { cl.close(); } catch (Exception ignored) {}
        }
    }

    /** {package, authority} of SmartTube's exported provider, or null if SmartTube is not installed. */
    private static String[] findProvider(Context c) {
        PackageManager pm = c.getPackageManager();
        for (String p : RedirectService.SMARTTUBE_PKGS) {
            PackageInfo info;
            try { info = pm.getPackageInfo(p, PackageManager.GET_PROVIDERS); }
            catch (PackageManager.NameNotFoundException e) { continue; }
            String auth = null;
            if (info.providers != null) for (ProviderInfo pi : info.providers) {
                if (!pi.exported || pi.authority == null || pi.readPermission != null) continue;
                String a = pi.authority.split(";")[0];
                if (pi.name != null && pi.name.endsWith("VideoContentProvider")) { auth = a; break; }
                if (auth == null) auth = a;
            }
            return new String[]{p, auth != null ? auth : p};
        }
        return null;
    }

    private Prewarm() {}
}
