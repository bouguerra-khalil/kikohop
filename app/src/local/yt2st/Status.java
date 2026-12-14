package local.yt2st;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Process-wide status shared by the service and the status screen. */
final class Status {
    static final String TAG = "YT2ST";

    // Log watcher
    static volatile String logState = "not started";
    static volatile long logLinesSeen = 0;      // cobalt lines read (proves log access works)
    static volatile long logLastLineAt = 0;

    // adb log relay (relay/yt2st_relay.sh): heartbeat every 60 s
    static volatile long relayLastSeen = 0;
    static boolean relayAlive() { return relayLastSeen > 0 && System.currentTimeMillis() - relayLastSeen < 150_000; }

    // In-app log reader: true while the current logcat session has Android's approval.
    static volatile boolean logApproved = false;

    // ---- self-ADB (SelfAdb.java): logcat through the TV's own adbd, no prompt ----
    static volatile boolean selfAdbStreaming = false;   // logcat stream open
    static volatile long selfAdbLastSeen = 0;           // connect time / last line read
    static volatile String selfAdbState = "not started";
    static boolean selfAdbAlive() { return selfAdbStreaming; }
    // ---- end self-ADB ----

    /** A log source (self-ADB, relay or approved in-app reader) is available: the Lounge remote can stay off. */
    static boolean logRouteAvailable() { return selfAdbAlive() || relayAlive() || logApproved; }

    // Media-session access (SmartTube's playback state, used by "When video ends")
    static volatile Boolean mediaAccess = null;

    // YouTube navigations seen in its log (elapsedRealtime): used to confirm KikoHop's Back left the watch page.
    static volatile long ytWatchNavAt = 0, ytOtherNavAt = 0;

    // Lounge remote
    static volatile String loungeState = "not started";
    static volatile long loungeLastEventAt = 0;

    // Dispatcher
    static volatile String foregroundPkg = "?";
    static volatile String lastRedirect = "none yet";
    static volatile long lastRedirectAt = 0;
    static volatile int redirectCount = 0;
    static volatile boolean serviceRunning = false;

    private static final ArrayDeque<String> events = new ArrayDeque<>();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss", Locale.US);

    static synchronized void event(String msg) {
        String line = FMT.format(new Date()) + "  " + msg;
        Log.i(TAG, msg);
        events.addFirst(line);
        while (events.size() > 25) events.removeLast();
    }

    static synchronized String recentEvents() {
        StringBuilder sb = new StringBuilder();
        for (String e : events) sb.append(e).append('\n');
        return sb.toString();
    }

    static String ago(long t) {
        if (t == 0) return "never";
        long s = (System.currentTimeMillis() - t) / 1000;
        return s < 60 ? s + "s ago" : (s / 60) + "m ago";
    }

    // ---- preferences ----
    static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("yt2st", Context.MODE_PRIVATE);
    }

    static boolean enabled(Context c) { return prefs(c).getBoolean("enabled", true); }
    static void setEnabled(Context c, boolean on) { prefs(c).edit().putBoolean("enabled", on).apply(); }

    /** Off (default): redirect at once. Wait: wait ~1-3 s (behind a black screen) for YouTube's resume position. */
    static final String RESUME_OFF = "off", RESUME_WAIT = "wait";

    /** off (default) or wait. Any other saved value (e.g. the removed "async" mode) reads as off. */
    static String resumeMode(Context c) {
        return RESUME_WAIT.equals(prefs(c).getString("resumeMode", RESUME_OFF)) ? RESUME_WAIT : RESUME_OFF;
    }
    static void setResumeMode(Context c, String m) { prefs(c).edit().putString("resumeMode", m).apply(); }
    static String nextResumeMode(String m) { return RESUME_WAIT.equals(m) ? RESUME_OFF : RESUME_WAIT; }
    /** Black "KikoHop → SmartTube…" screen while switching (hides YouTube's player). */
    /** Install new KikoHop releases automatically (at a quiet moment) instead of waiting for "Install". */
    static boolean autoUpdate(Context c) { return true; }   // always on (no setting)

    static boolean coverEnabled(Context c) { return prefs(c).getBoolean("cover", true); }

    /** Keep the hopping screen until SmartTube's video is actually playing (instead of SmartTube's own spinner). */
    static boolean coverUntilPlaying(Context c) { return prefs(c).getBoolean("coverUntilPlaying", true); }
    static void setCoverUntilPlaying(Context c, boolean on) { prefs(c).edit().putBoolean("coverUntilPlaying", on).apply(); }
    static void setCoverEnabled(Context c, boolean on) { prefs(c).edit().putBoolean("cover", on).apply(); }

    /** Show the selected video's thumbnail and title on the hopping screen (HopScreen.java). */
    static boolean coverShowVideo(Context c) { return prefs(c).getBoolean("coverVideo", true); }
    static void setCoverShowVideo(Context c, boolean on) { prefs(c).edit().putBoolean("coverVideo", on).apply(); }

    /** Mute the TV sound while switching (silences YouTube's player/ad). */
    static boolean muteEnabled(Context c) { return prefs(c).getBoolean("mute", false); }
    static void setMuteEnabled(Context c, boolean on) { prefs(c).edit().putBoolean("mute", on).apply(); }


    private Status() {}
}
