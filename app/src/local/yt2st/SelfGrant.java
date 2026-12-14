package local.yt2st;

import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;

/**
 * Setup without a computer: once KikoHop is paired with the TV's wireless debugging (self-ADB), it
 * runs the one-time adb grants itself, as the adb shell user, and checks the result:
 *   pm grant local.yt2st android.permission.READ_LOGS
 *   pm grant local.yt2st android.permission.WRITE_SECURE_SETTINGS
 *   cmd notification allow_listener local.yt2st/local.yt2st.MediaListener
 * Idempotent: only missing grants are run. Runs after each self-ADB connect (quiet when nothing is
 * missing) and from the setup wizard. One activity event per grant; a grant that fails is not
 * retried automatically for {@link #RETRY_MS}.
 *
 * Also switches KikoHop's own accessibility service on (setup wizard), keeping other services.
 */
final class SelfGrant {
    static final int READ_LOGS = 0, WRITE_SECURE_SETTINGS = 1, LISTENER = 2, COUNT = 3;
    private static final String[] PERMS = {
            "android.permission.READ_LOGS", "android.permission.WRITE_SECURE_SETTINGS", null};
    /** Short names for the activity list. */
    private static final String[] NAMES = {"READ_LOGS", "WRITE_SECURE_SETTINGS", "notification access"};
    /** Plain-language labels for the setup wizard. */
    static final String[] LABELS = {
            "Read YouTube's log (instant hop)",
            "Turn wireless debugging back on after a restart",
            "See SmartTube's playback (When video ends)"};

    static final String A11Y_COMPONENT = "local.yt2st/local.yt2st.RedirectService";
    private static final long RETRY_MS = 10 * 60_000;
    private static final long EXEC_TIMEOUT_MS = 15_000;

    /**
     * Order of the grants. READ_LOGS comes last: it adds the "log" group id, so Android kills
     * KikoHop's process right after granting it ("permission grant or revoke changed gids", seen on
     * the TV). The accessibility service is restarted by Android at once; {@link #afterRestart}
     * then logs the result and brings back the screen that was open.
     */
    private static final int[] ORDER = {WRITE_SECURE_SETTINGS, LISTENER, READ_LOGS};
    private static final String PREF_PENDING = "grantPendingReadLogs", PREF_REOPEN = "grantReopen";

    private static final long[] lastFailAt = new long[COUNT];
    private static final Object lock = new Object();
    private static boolean running;
    /** Last outcome for the wizard ("" = nothing tried yet). */
    static volatile String lastResult = "";

    private SelfGrant() {}

    // ---------------- state ----------------

    static boolean granted(Context c, int item) {
        if (item == LISTENER) return listenerGranted(c);
        return c.checkSelfPermission(PERMS[item]) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean allGranted(Context c) {
        for (int i = 0; i < COUNT; i++) if (!granted(c, i)) return false;
        return true;
    }

    static boolean isRunning() { synchronized (lock) { return running; } }

    private static boolean listenerGranted(Context c) {
        ComponentName cn = new ComponentName(c, MediaListener.class);
        if (Build.VERSION.SDK_INT >= 27) {
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            return nm != null && nm.isNotificationListenerAccessGranted(cn);
        }
        String v = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
        return v != null && (":" + v + ":").contains(":" + cn.flattenToString() + ":");
    }

    /** Android user id of this app (0 on most TVs); the shell commands target it explicitly. */
    private static int userId() { return android.os.Process.myUid() / 100_000; }

    private static String command(Context c, int item) {
        if (item == LISTENER) {
            return "cmd notification allow_listener " + new ComponentName(c, MediaListener.class).flattenToString() + " " + userId();
        }
        return "pm grant --user " + userId() + " " + c.getPackageName() + " " + PERMS[item];
    }

    // ---------------- grants ----------------

    /** After a self-ADB connect: re-apply missing grants in the background; silent when all are granted. */
    static void afterConnect(Context c) {
        afterRestart(c, true);
        if (allGranted(c)) return;
        startAsync(c, false);
    }

    /**
     * After the process restart caused by granting READ_LOGS: log the outcome once and, when
     * {@code reopen}, bring back the KikoHop screen that was in front (within a minute).
     */
    static void afterRestart(Context c, boolean reopen) {
        android.content.SharedPreferences p = Status.prefs(c);
        long at = p.getLong(PREF_PENDING, 0);
        if (at == 0) return;
        String screen = p.getString(PREF_REOPEN, "");
        p.edit().remove(PREF_PENDING).remove(PREF_REOPEN).apply();
        if (granted(c, READ_LOGS)) {
            Status.event("self-ADB: granted READ_LOGS (KikoHop restarted to apply it)");
            lastResult = allGranted(c) ? "All permissions granted ✓" : "";
        } else {
            lastFailAt[READ_LOGS] = System.currentTimeMillis();
            Status.event("self-ADB: could not grant READ_LOGS");
        }
        if (!reopen || screen.isEmpty() || System.currentTimeMillis() - at > 60_000) return;
        Class<?> cls = "setup".equals(screen) ? SetupActivity.class : MainActivity.class;
        Context ctx = RedirectService.instance != null ? RedirectService.instance : c.getApplicationContext();
        try {
            ctx.startActivity(new android.content.Intent(ctx, cls)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP));
        } catch (Exception ignored) {}
    }

    /** From the setup wizard. {@code userAsked} skips the retry pause after a failure. */
    static void startAsync(Context c, boolean userAsked) {
        Context app = c.getApplicationContext();
        synchronized (lock) {
            if (running) return;
            running = true;
        }
        new Thread(() -> {
            try {
                run(app, userAsked);
            } finally {
                synchronized (lock) { running = false; }
            }
        }, "yt2st-selfgrant").start();
    }

    private static void run(Context c, boolean force) {
        long now = System.currentTimeMillis();
        int done = 0, failed = 0;
        for (int i : ORDER) {
            if (granted(c, i)) continue;
            if (!force && now - lastFailAt[i] < RETRY_MS) continue;
            lastResult = "Granting " + LABELS[i].toLowerCase(java.util.Locale.US) + "…";
            if (i == READ_LOGS) {
                // Android restarts KikoHop right after this grant (see ORDER): remember it synchronously.
                String screen = SetupActivity.inFront ? "setup" : LogAccessGuard.screenInFront ? "main" : "";
                if (screen.isEmpty() && now - PairGrabFlow.returnedAt < 15_000) {
                    // Just paired: the screen PairGrabFlow is bringing back may not be resumed yet.
                    screen = PairGrabFlow.returnedTo == SetupActivity.class ? "setup" : "main";
                }
                Status.prefs(c).edit().putLong(PREF_PENDING, now).putString(PREF_REOPEN, screen).commit();
            }
            String out;
            try {
                out = SelfAdb.exec(c, command(c, i), EXEC_TIMEOUT_MS).trim();
            } catch (Exception e) {
                // No connection: nothing else can work either. One event, then wait for the next try.
                for (int j = 0; j < COUNT; j++) lastFailAt[j] = now;
                Status.prefs(c).edit().remove(PREF_PENDING).remove(PREF_REOPEN).apply();
                lastResult = "Could not reach wireless debugging: " + e.getMessage();
                Status.event("self-ADB: grants not applied (" + e.getMessage() + ")");
                return;
            }
            if (i == READ_LOGS) Status.prefs(c).edit().remove(PREF_PENDING).remove(PREF_REOPEN).apply();   // not restarted
            if (waitGranted(c, i)) {
                lastFailAt[i] = 0;
                done++;
                Status.event("self-ADB: granted " + NAMES[i]);
            } else {
                lastFailAt[i] = now;
                failed++;
                String why = out.isEmpty() ? "no change" : out.length() > 120 ? out.substring(0, 120) + "…" : out;
                Status.event("self-ADB: could not grant " + NAMES[i] + ": " + why.replace('\n', ' '));
            }
        }
        if (granted(c, LISTENER)) MediaListener.smartTube(c);   // refresh Status.mediaAccess
        if (allGranted(c)) lastResult = done > 0 ? "All permissions granted ✓" : "";
        else if (failed > 0) lastResult = failed + " permission(s) could not be granted — see recent activity";
    }

    /** Permission changes reach this process within a moment; poll briefly. */
    private static boolean waitGranted(Context c, int item) {
        for (int k = 0; k < 10; k++) {
            if (granted(c, item)) return true;
            try { Thread.sleep(200); } catch (InterruptedException e) { return granted(c, item); }
        }
        return false;
    }

    // ---------------- accessibility service ----------------

    /** KikoHop's service is listed in Settings (it may still be starting). */
    static boolean accessibilityListed(Context c) {
        String cur = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return containsService(cur);
    }

    private static boolean containsService(String list) {
        if (list == null) return false;
        for (String s : list.split(":")) {
            if (s.equalsIgnoreCase(A11Y_COMPONENT) || s.equalsIgnoreCase("local.yt2st/.RedirectService")) return true;
        }
        return false;
    }

    /** Whether KikoHop can switch its accessibility service on by itself (directly or via self-ADB). */
    static boolean canEnableAccessibility(Context c) {
        return c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED
                || SelfAdb.isPaired(c);
    }

    /**
     * Adds KikoHop's service to enabled_accessibility_services (keeping the others) and sets
     * accessibility_enabled=1. Directly with WRITE_SECURE_SETTINGS, otherwise through self-ADB.
     * Blocking (self-ADB = network): call off the main thread. Returns null on success, else why not.
     */
    static String enableAccessibility(Context c) {
        String cur = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (cur == null || cur.equals("null")) cur = "";
        String next = containsService(cur) ? cur : cur.isEmpty() ? A11Y_COMPONENT : cur + ":" + A11Y_COMPONENT;
        try {
            if (c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED) {
                if (!next.equals(cur)) Settings.Secure.putString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next);
                Settings.Secure.putInt(c.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            } else if (SelfAdb.isPaired(c)) {
                String cmd = (next.equals(cur) ? "" : "settings put secure enabled_accessibility_services " + shellQuote(next) + " && ")
                        + "settings put secure accessibility_enabled 1";
                String out = SelfAdb.exec(c, cmd, EXEC_TIMEOUT_MS).trim();
                if (!out.isEmpty()) Status.event("self-ADB: settings said: " + out.replace('\n', ' '));
            } else {
                return "KikoHop is not paired yet, so it cannot do this itself";
            }
        } catch (Exception e) {
            return e.getMessage();
        }
        if (!accessibilityListed(c)) return "Android did not keep the setting";
        Status.event("accessibility service switched on by KikoHop");
        return null;
    }

    private static String shellQuote(String s) { return "'" + s.replace("'", "'\\''") + "'"; }
}
