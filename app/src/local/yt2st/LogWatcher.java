package local.yt2st;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Source 1: YouTube TV is a Cobalt web app; Cobalt logs every page navigation, e.g.
 *   I cobalt : [...shell.cc:688] Navigated to https://www.youtube.com/tv#/watch?v=VIDEO_ID
 * Needs READ_LOGS (granted once over adb).
 */
final class LogWatcher extends Thread {
    interface Listener { void onLogVideo(String videoId, int startSec); }

    private static final Pattern NAV = Pattern.compile("Navigated to https://www\\.youtube\\.com/tv#/watch\\?(\\S*)");
    private static final Pattern VID = Pattern.compile("(?:^|&)v=([A-Za-z0-9_-]{11})");
    private static final Pattern T = Pattern.compile("(?:^|&)t=(\\d+)");

    private final Context ctx;
    private final Listener listener;
    private volatile boolean running = true;
    private volatile Process proc;

    LogWatcher(Context ctx, Listener l) {
        super("yt2st-logwatcher");
        this.ctx = ctx.getApplicationContext();
        this.listener = l;
        setDaemon(true);
    }

    static volatile LogWatcher current;

    /**
     * Android 13+ only shows the "allow access to device logs" prompt when the app is in front
     * at the moment logcat starts. The status screen calls this so the prompt can appear.
     */
    static void restartForConsent() {
        LogWatcher w = current;
        if (w == null || Status.logApproved) return;
        w.armed = true;
        w.interrupt();              // wake the idle wait below
        w.restartRequested = true;
        Process p = w.proc;
        if (p != null) p.destroy();
    }

    /**
     * Android 11/12 have no consent dialog: there a restart from the background works. Used by
     * LogAccessGuard's retries; never call it on Android 13+ (see {@link #armed}).
     */
    static void restartInBackground() {
        LogWatcher w = current;
        if (w == null || Status.logApproved || Build.VERSION.SDK_INT >= 33) return;
        w.armed = true;
        w.interrupt();
        w.restartRequested = true;
        Process p = w.proc;
        if (p != null) p.destroy();
    }

    /** When logcat was last started (LogAccessGuard: Android refuses a new consent request for ~1 min). */
    static volatile long lastStartAt;

    private volatile boolean restartRequested;
    /**
     * Do not start logcat from the background on Android 13+: Android refuses it silently and then
     * also refuses a foreground retry for about a minute. Start only once the status screen asks
     * (armed). After a session ends (access lost), disarm again: LogAccessGuard decides when to retry.
     */
    private volatile boolean armed = Build.VERSION.SDK_INT < 33;

    void shutdown() {
        running = false;
        Process p = proc;
        if (p != null) p.destroy();
        interrupt();
    }

    @Override public void run() {
        current = this;
        long backoff = 2000;
        while (running) {
            if (ctx.checkSelfPermission("android.permission.READ_LOGS") != PackageManager.PERMISSION_GRANTED) {
                Status.logState = "READ_LOGS not granted (run: adb shell pm grant local.yt2st android.permission.READ_LOGS)";
                sleepQuietly(10000);
                continue;
            }
            if (!armed) {
                if (!Status.logState.startsWith("stopped")) Status.logState = "idle (starts when the status screen is open)";
                sleepQuietly(60000);
                continue;
            }
            boolean wasApproved = false;
            try {
                // -T 1: only new lines from now on. Cobalt lines carry the video ID; ActivityTaskManager
                // lines (other processes) prove that Android granted log access to this session.
                Status.logApproved = false;
                restartRequested = false;   // a request that woke the idle wait is now served
                lastStartAt = System.currentTimeMillis();
                proc = Runtime.getRuntime().exec(new String[]{"logcat", "-v", "brief", "-T", "1",
                        "cobalt:I", "ActivityTaskManager:I", "ActivityManager:I", "*:S"});
                Status.logState = "running (waiting for Android's log-access approval)";
                BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream()), 8192);
                String line;
                String own = "(" + android.os.Process.myPid() + ")";
                while (running && (line = r.readLine()) != null) {
                    if (line.contains(own)) continue;          // our own lines are always visible
                    if (!Status.logApproved) {
                        Status.logApproved = true;
                        Status.event("in-app log reader: access granted");
                        LoungeClient.yieldToRelay();
                    }
                    Status.logState = "running";
                    backoff = 2000;
                    if (!line.contains("cobalt")) continue;
                    Status.logLinesSeen++;
                    Status.logLastLineAt = System.currentTimeMillis();
                    Matcher m = NAV.matcher(line);
                    if (!m.find()) continue;
                    String query = m.group(1);
                    Matcher v = VID.matcher(query);
                    if (!v.find()) continue;
                    Matcher t = T.matcher(query);
                    int start = t.find() ? Integer.parseInt(t.group(1)) : -1;
                    listener.onLogVideo(v.group(1), start);
                }
                Status.logState = "logcat exited; restarting";
            } catch (Exception e) {
                Status.logState = "error: " + e.getMessage();
            } finally {
                wasApproved = Status.logApproved;
                Status.logApproved = false;
                Process p = proc;
                if (p != null) p.destroy();
            }
            if (restartRequested) {
                restartRequested = false;
                backoff = 2000;
                sleepQuietly(200);
                continue;
            }
            if (!running) break;
            if (Build.VERSION.SDK_INT >= 33) {
                // A background restart would be refused (and block the next prompt for ~1 min):
                // stop here; LogAccessGuard retries / prompts while KikoHop is in front.
                armed = false;
                Status.logState = "stopped: " + (wasApproved ? "log access lost" : "logcat ended")
                        + " (restarts when the status screen is open)";
                if (wasApproved) Status.event("in-app log reader: access lost (logcat ended)");
                continue;
            }
            sleepQuietly(backoff);
            backoff = Math.min(backoff * 2, 60000);
        }
        Status.logState = "stopped";
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
