package local.yt2st;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Handler;
import android.os.PowerManager;

import java.util.HashSet;
import java.util.Set;

/**
 * Keeps a log source (in-app reader, adb relay, self-ADB: anything that makes
 * Status.logRouteAvailable() true) or gets the user to restore it: "retry 3 times, then prompt".
 *
 *   start of the service  → after 20 s without a source: prompt (the after-boot screen, as before)
 *   source lost later     → 3 quiet retries, 20 s / 60 s / 120 s apart
 *   retries used up       → prompt at the next safe moment (see safeMoment())
 *   prompt unanswered     → 30 min cool-down, then retries + prompt again; at most 3 prompts
 *                           until a source comes back (then everything resets)
 *
 * Android 13+ shows the log-access consent only while KikoHop itself is in front when logcat
 * starts. A logcat started in the background is refused silently AND makes Android refuse a
 * foreground request for about a minute. So on Android 13+ a retry never starts logcat in the
 * background: it asks for consent only when KikoHop's screen is in front, and otherwise just checks
 * whether another source (relay, self-ADB) came back. On Android 11/12 (no consent dialog) a retry
 * restarts the in-app reader directly.
 */
final class LogAccessGuard {
    static final int OK = 0, BOOT = 1, RETRYING = 2, WAIT_PROMPT = 3, PROMPTED = 4, GAVE_UP = 5, PAUSED = 6, NO_PERMISSION = 7;

    private static final long TICK_MS = 2000;
    private static final long BOOT_PROMPT_MS = 20_000;                 // same as the old after-boot screen
    private static final long[] RETRY_DELAYS_MS = {20_000, 60_000, 120_000};
    private static final long RESULT_WAIT_MS = 15_000;                 // after the 3rd retry, before prompting
    static final long COOL_DOWN_MS = 30 * 60_000;
    /** COOL_DOWN_MS, shortened only by the adb test hook (Updater.DebugReceiver, guard_cooldown_s). */
    static volatile long coolDownMs = COOL_DOWN_MS;
    private static final int MAX_PROMPTS = 3;
    private static final long CONSENT_BLOCK_MS = 60_000;               // Android's refusal cache
    private static final long SAFE_STABLE_MS = 8000;                   // same app in front for this long
    private static final long AFTER_HOP_MS = 30_000;                   // no prompt right after a hop

    static final int RETRIES = RETRY_DELAYS_MS.length;

    // ---- shared with the status screen ----
    static volatile int state = BOOT;
    static volatile int retry;                 // 1..RETRIES while RETRYING
    static volatile int prompts;
    /** Set by MainActivity while it is resumed (KikoHop's own screen is in front). */
    static volatile boolean screenInFront;

    private final RedirectService svc;
    private final Handler h;
    private final long startedAt = System.currentTimeMillis();
    private long nextAt, promptedAt;
    private String fgPkg = "";
    private long fgSince = System.currentTimeMillis();
    private Set<String> homePkgs;

    LogAccessGuard(RedirectService svc, Handler h) {
        this.svc = svc;
        this.h = h;
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            try { step(); } catch (Exception e) { Status.event("log guard: " + e.getMessage()); }
            h.postDelayed(this, TICK_MS);
        }
    };

    void start() {
        state = BOOT;
        retry = 0;
        prompts = 0;
        h.postDelayed(tick, TICK_MS);
    }

    void stop() { h.removeCallbacks(tick); }

    // ---------------- state machine (main thread) ----------------

    private void step() {
        long now = System.currentTimeMillis();
        String fg = Status.foregroundPkg;
        if (!fg.equals(fgPkg)) { fgPkg = fg; fgSince = now; }

        if (Status.logRouteAvailable()) {
            if (state != OK && state != BOOT) Status.event("log source back: leaving slow mode");
            state = OK;
            retry = 0;
            prompts = 0;
            return;
        }
        // self-ADB is paired but still connecting (Wi-Fi/adbd come up late after boot): give it up to 90 s.
        if (SelfAdb.startingUp(svc)) return;
        if (state == BOOT) {
            if (now - startedAt < BOOT_PROMPT_MS) return;
            if (blocked()) return;
            Status.event("no log source: asking for log access");
            waitForPrompt(now);
            return;
        }
        if (blocked()) return;

        switch (state) {
            case OK: case PAUSED: case NO_PERMISSION:       // source just lost (or the block just lifted)
                Status.event((state == OK ? "log source lost" : "no log source") + ": retrying (1/" + RETRIES
                        + " in " + RETRY_DELAYS_MS[0] / 1000 + " s)");
                beginRetries(now);
                break;
            case RETRYING:
                if (now < nextAt) break;
                attempt(now);
                if (retry < RETRIES) { retry++; nextAt = now + RETRY_DELAYS_MS[retry - 1]; }
                else waitForPrompt(now + RESULT_WAIT_MS);
                break;
            case WAIT_PROMPT:
                if (now >= nextAt && safeMoment(now)) prompt(now);
                break;
            case PROMPTED:
                if (now - promptedAt < coolDownMs) break;
                if (prompts >= MAX_PROMPTS) {
                    state = GAVE_UP;
                    Status.event("slow mode: no more automatic prompts; open KikoHop and press Allow");
                } else {
                    beginRetries(now);
                }
                break;
            default:
                break;
        }
    }

    /** Nothing to retry for: hopping switched off, or READ_LOGS missing (no consent dialog without it). */
    private boolean blocked() {
        if (!Status.enabled(svc)) { state = PAUSED; return true; }
        if (svc.checkSelfPermission("android.permission.READ_LOGS") != PackageManager.PERMISSION_GRANTED) {
            state = NO_PERMISSION;
            return true;
        }
        return false;
    }

    private void beginRetries(long now) {
        state = RETRYING;
        retry = 1;
        nextAt = now + RETRY_DELAYS_MS[0];
    }

    private void waitForPrompt(long notBefore) {
        if (prompts >= MAX_PROMPTS) { state = GAVE_UP; return; }
        state = WAIT_PROMPT;
        nextAt = notBefore;
    }

    private void attempt(long now) {
        String n = retry + "/" + RETRIES;
        if (screenInFront) {
            if (now - LogWatcher.lastStartAt > CONSENT_BLOCK_MS) {
                LogWatcher.restartForConsent();
                Status.event("retry " + n + ": asked Android for log access (KikoHop is in front)");
            } else {
                Status.event("retry " + n + ": waiting for the log-access prompt");
            }
        } else if (Build.VERSION.SDK_INT < 33) {
            LogWatcher.restartInBackground();
            Status.event("retry " + n + ": restarted the log reader");
        } else {
            Status.event("retry " + n + ": no log source yet");
        }
    }

    private void prompt(long now) {
        prompts++;
        promptedAt = now;
        state = PROMPTED;
        if (screenInFront) {
            if (now - LogWatcher.lastStartAt > CONSENT_BLOCK_MS) LogWatcher.restartForConsent();
            Status.event("slow mode: asked for log access (prompt " + prompts + "/" + MAX_PROMPTS + ")");
            return;
        }
        Status.event("slow mode: opening KikoHop for the log-access prompt (" + prompts + "/" + MAX_PROMPTS + ")");
        // "boot": MainActivity closes itself again once a log source is available.
        Intent i = new Intent(svc, MainActivity.class).putExtra("boot", true).putExtra("slowMode", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try { svc.startActivity(i); } catch (Exception e) { Status.event("could not open status screen: " + e.getMessage()); }
    }

    /**
     * Opening the screen must not interrupt someone watching. Safe = the screen is on, no hop in the
     * last 30 s, the same app in front for 8 s, and that app is:
     *  - the launcher (home screen), or
     *  - YouTube, but only while the YouTube remote can still hop (in slow mode every selected video
     *    goes to SmartTube, so YouTube in front means browsing), or
     *  - unknown (no app switch seen since the service started, e.g. right after boot).
     * SmartTube or any other app in front = maybe playing: wait. Leaving SmartTube (Back returns to
     * YouTube's page, or Home) is what ends the wait, i.e. after the current hop's video.
     */
    private boolean safeMoment(long now) {
        if (screenInFront) return true;
        PowerManager pm = (PowerManager) svc.getSystemService(Context.POWER_SERVICE);
        if (pm != null && !pm.isInteractive()) return false;
        if (now - Status.lastRedirectAt < AFTER_HOP_MS) return false;
        if (now - fgSince < SAFE_STABLE_MS) return false;
        String fg = Status.foregroundPkg;
        if (fg.equals("?") || isHome(fg)) return true;
        return fg.equals(RedirectService.YT_PKG) && LoungeClient.isPaired(svc)
                && Status.loungeState.startsWith("connected");
    }

    private boolean isHome(String pkg) {
        if (homePkgs == null) {
            Set<String> s = new HashSet<>();
            s.add("com.google.android.apps.tv.launcherx");
            s.add("com.google.android.tvlauncher");
            s.add("com.google.android.leanbacklauncher");
            try {
                Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
                for (ResolveInfo r : svc.getPackageManager().queryIntentActivities(home, 0))
                    if (r.activityInfo != null) s.add(r.activityInfo.packageName);
            } catch (Exception ignored) {}
            s.remove("com.android.settings");    // fallback home on some builds; not a "browse" screen
            homePkgs = s;
        }
        return homePkgs.contains(pkg);
    }

    // ---------------- status screen ----------------

    /** One line for the "Video detection" card when no log source is available. */
    static String describe() {
        switch (state) {
            case BOOT: return "Starting — waiting for a log source";
            case RETRYING: return "Retrying log access (" + retry + "/" + RETRIES + ")… — using the slower fallback";
            case WAIT_PROMPT: return "Slow mode — KikoHop will ask for log access when you're back on the home screen or YouTube";
            case PROMPTED: return "Waiting for \"Allow one-time access\" — using the slower fallback";
            case GAVE_UP: return "Slow mode — press the banner above, then Allow (automatic prompts paused)";
            case PAUSED: return "No log source (hopping is off)";
            case NO_PERMISSION: return "READ_LOGS not granted — run: adb shell pm grant local.yt2st android.permission.READ_LOGS";
            default: return "Waiting for \"Allow one-time access\" — using the slower fallback";
        }
    }
}
