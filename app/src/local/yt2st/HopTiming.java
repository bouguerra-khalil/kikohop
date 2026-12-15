package local.yt2st;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Speed stats per hop, measured from the moment KikoHop saw the selection ("click": the Cobalt log
 * line or Lounge event reached KikoHop) to
 *   - SmartTube opened: {@link RedirectService} fired the intent, and
 *   - first frame: SmartTube's media session reports PLAYING for the hopped video.
 * The first-frame moment comes from the loading screen's own wait ({@link #playing}) or, when that
 * screen is off, from a light 100 ms media-session poll here (stops at PLAYING, 20 s at most).
 * Without notification-listener access the first frame is recorded as unknown.
 * The last 50 hops are kept in prefs ("hopTimes" = "open:play;open:play…", ms, play -1 = unknown).
 * Main thread only, except {@link #summary} (reads prefs).
 */
final class HopTiming {

    private static final String KEY = "hopTimes";
    private static final int WINDOW = 50;
    private static final long POLL_MS = 100;
    private static final long PLAY_TIMEOUT_MS = 20_000;
    /** The same video selected again within this window is an echo of the same click. */
    private static final long ECHO_MS = 10_000;

    // last accepted selection (not yet hopped)
    private static String selId;
    private static long selAt;

    // current hop
    private static String hopId;
    private static long hopSelAt, hopOpenAt;
    private static boolean hopDone = true;
    private static Context app;
    private static Handler handler;

    /** A new selection was accepted by the dispatcher; {@code at} = elapsedRealtime when it arrived. */
    static void selected(String id, long at) {
        if (id.equals(selId) && at - selAt < ECHO_MS) return;
        selId = id;
        selAt = at;
    }

    /** SmartTube was just opened on {@code id}. */
    static void opened(Context c, String id, Handler h) {
        long now = SystemClock.elapsedRealtime();
        finish(-1);   // a previous hop still waiting for its first frame: record it as unknown
        app = c.getApplicationContext();
        handler = h;
        hopId = id;
        hopOpenAt = now;
        hopSelAt = id.equals(selId) && now - selAt < 30_000 ? selAt : now;
        selId = null;
        hopDone = false;
        h.removeCallbacks(poll);
        h.postDelayed(poll, POLL_MS);
    }

    /** Loading screen saw SmartTube PLAYING (RedirectService.waitForPlayback). */
    static void playing(MediaController mc) {
        if (!hopDone && playingHopped(mc)) finish(SystemClock.elapsedRealtime());
    }

    private static final Runnable poll = new Runnable() {
        @Override public void run() {
            if (hopDone) return;
            long now = SystemClock.elapsedRealtime();
            if (now - hopOpenAt > PLAY_TIMEOUT_MS) { finish(-1); return; }
            MediaController mc = MediaListener.smartTube(app);
            if (Boolean.FALSE.equals(Status.mediaAccess)) { finish(-1); return; }   // no listener access
            if (playingHopped(mc)) { finish(now); return; }
            handler.postDelayed(this, POLL_MS);
        }
    };

    /** PLAYING, set after the hop (not a stale state from the previous video), for the hopped ID if reported. */
    private static boolean playingHopped(MediaController mc) {
        PlaybackState s = mc == null ? null : mc.getPlaybackState();
        if (s == null || s.getState() != PlaybackState.STATE_PLAYING) return false;
        if (s.getLastPositionUpdateTime() < hopOpenAt) return false;
        MediaMetadata md = mc.getMetadata();
        String id = md == null ? null : md.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        return id == null || hopId == null || id.contains(hopId);
    }

    /** Ends the current hop; {@code playAt} = elapsedRealtime of the first frame, or -1 if unknown. */
    private static void finish(long playAt) {
        if (hopDone) return;
        hopDone = true;
        if (handler != null) handler.removeCallbacks(poll);
        long open = hopOpenAt - hopSelAt;
        long play = playAt < 0 ? -1 : playAt - hopSelAt;
        store(app, open, play);
        Status.event("speed " + hopId + ": click → SmartTube " + sec(open) + " · click → first frame "
                + (play < 0 ? "unknown" : sec(play)));
    }

    private static synchronized void store(Context c, long open, long play) {
        if (c == null) return;
        SharedPreferences p = Status.prefs(c);
        List<String> l = split(p.getString(KEY, ""));
        l.add(open + ":" + play);
        while (l.size() > WINDOW) l.remove(0);
        p.edit().putString(KEY, String.join(";", l)).apply();
    }

    /**
     * "Speed: avg 2.9 s · best 2.3 s · last 3.1 s (click → first frame)", a click → SmartTube line when
     * no first frame is known, or null before the first measured hop.
     */
    static synchronized String summary(Context c) {
        List<String> l = split(Status.prefs(c).getString(KEY, ""));
        if (l.isEmpty()) return null;
        long sum = 0, best = Long.MAX_VALUE, last = -1, openSum = 0;
        int n = 0;
        for (String e : l) {
            int i = e.indexOf(':');
            if (i < 0) continue;
            long open, play;
            try { open = Long.parseLong(e.substring(0, i)); play = Long.parseLong(e.substring(i + 1)); }
            catch (NumberFormatException bad) { continue; }
            openSum += open;
            last = play;
            if (play < 0) continue;
            sum += play;
            best = Math.min(best, play);
            n++;
        }
        if (n == 0) {
            return "Speed: click → SmartTube avg " + sec(openSum / l.size()) + " (first frame unknown: needs notification access)";
        }
        return "Speed: avg " + sec(sum / n) + "  ·  best " + sec(best) + "  ·  last " + (last < 0 ? "?" : sec(last))
                + "  (click → first frame)";
    }

    /** Click → first frame figures over the last hops: {median, best, last, slowCount, n} in ms (or -1). */
    static final long SLOW_MS = 7000;   // above this SmartTube was starting cold (measured ~9.5 s cold vs 3-4 s warm)

    static synchronized long[] figures(Context c) {
        List<String> l = split(Status.prefs(c).getString(KEY, ""));
        List<Long> plays = new ArrayList<>();
        long last = -1;
        for (String e : l) {
            int i = e.indexOf(':');
            if (i < 0) continue;
            long play;
            try { play = Long.parseLong(e.substring(i + 1)); } catch (NumberFormatException bad) { continue; }
            if (play <= 0 || play > PLAY_TIMEOUT_MS) continue;   // unknown / interrupted
            plays.add(play);
            last = play;
        }
        if (plays.isEmpty()) return new long[]{-1, -1, -1, 0, 0};
        List<Long> warm = new ArrayList<>();
        long slow = 0, best = Long.MAX_VALUE;
        for (long v : plays) { best = Math.min(best, v); if (v > SLOW_MS) slow++; else warm.add(v); }
        List<Long> base = warm.isEmpty() ? plays : warm;          // typical = median of warm starts
        java.util.Collections.sort(base);
        long median = base.get(base.size() / 2);
        return new long[]{median, best, last, slow, plays.size()};
    }

    static String secs(long ms) { return sec(ms); }

    private static List<String> split(String s) {
        List<String> l = new ArrayList<>();
        for (String e : s.split(";")) if (!e.isEmpty()) l.add(e);
        return l;
    }

    private static String sec(long ms) { return String.format(Locale.US, "%.1f s", ms / 1000.0); }

    private HopTiming() {}
}
