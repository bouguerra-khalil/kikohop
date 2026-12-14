package local.yt2st;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;

import java.util.List;

/**
 * "When video ends": follows SmartTube's media session for a video KikoHop hopped, and when that
 * video finishes either goes back to YouTube (RETURN) or only notes it (AUTOPLAY: SmartTube plays
 * its next video by itself). OFF: nothing is tracked.
 *
 * Source facts (SmartTube PlaybackFragment / ExoPlayer MediaSessionConnector):
 *  - the session's METADATA_KEY_MEDIA_ID is the YouTube video ID, METADATA_KEY_DURATION its length;
 *  - ExoPlayer STATE_ENDED is published as PlaybackState.STATE_STOPPED;
 *  - at the end SmartTube may load the next video at once (metadata switches to another ID, the
 *    STOPPED state can be skipped), restart the same video (repeat), or close the player (session
 *    released). All three count as "finished" when the hopped video was within NEAR_END_MS of its end.
 * No polling: MediaSessionManager's active-sessions listener plus a MediaController.Callback,
 * registered only from a hop until the video ends or tracking stops.
 * Needs the notification-listener grant (MediaListener); without it nothing happens.
 * All methods run on the service's main thread.
 */
final class EndOfVideo {

    static final String OFF = "off", RETURN = "return", AUTOPLAY = "autoplay";

    static String mode(Context c) {
        String m = Status.prefs(c).getString("endMode", OFF);
        return RETURN.equals(m) || AUTOPLAY.equals(m) ? m : OFF;
    }
    static void setMode(Context c, String m) { Status.prefs(c).edit().putString("endMode", m).apply(); }
    static String next(String m) { return OFF.equals(m) ? RETURN : RETURN.equals(m) ? AUTOPLAY : OFF; }

    /** What happened at the end of the last followed video (status screen). */
    static volatile String lastAction = "";
    static volatile long lastAt = 0;

    /** SmartTube must show the hopped video in its session within this time, or tracking stops. */
    private static final long ARM_TIMEOUT_MS = 60_000;
    /** After the session disappears mid-video, wait this long for SmartTube to recreate it (engine restart). */
    private static final long REATTACH_MS = 15_000;
    /** "At the end" = within this of the duration. */
    private static final long NEAR_END_MS = 5_000;
    /** Back presses tried from SmartTube before falling back to YouTube's launch intent. */
    private static final int MAX_BACKS = 2;
    private static final long BACK_CHECK_MS = 900;

    private final AccessibilityService svc;
    private final Handler main;
    private final ComponentName listenerName;

    private String hoppedId;
    private boolean armed, sawPlaying, listening, warnedNoAccess;
    private long durMs = -1;
    private PlaybackState lastState;
    private MediaController mc;
    private MediaController.Callback cb;

    EndOfVideo(AccessibilityService svc, Handler main) {
        this.svc = svc;
        this.main = main;
        this.listenerName = new ComponentName(svc, MediaListener.class);
    }

    // ---------------- entry points ----------------

    /** A hop succeeded: follow this video in SmartTube (replaces any earlier one). */
    void onHop(String id) {
        stop();
        if (OFF.equals(mode(svc)) || id == null) return;
        hoppedId = id;
        if (!listen()) { hoppedId = null; return; }
        main.postDelayed(armTimeout, ARM_TIMEOUT_MS);
    }

    // ---- queue (SmartTubeQueue): videos KikoHop queued after the hopped one ----
    private final java.util.List<String> queued = new java.util.ArrayList<>();

    /** These videos follow the hopped one in SmartTube's queue: keep following them (RETURN after the last). */
    void setQueue(java.util.List<String> ids) {
        queued.clear();
        if (hoppedId != null && ids != null) queued.addAll(ids);
    }
    // ---- end queue ----

    void shutdown() {
        stop();
        main.removeCallbacks(returnStep0);
    }

    // ---------------- session discovery ----------------

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsListener = this::scan;

    private boolean listen() {
        try {
            MediaSessionManager m = (MediaSessionManager) svc.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (m == null) return false;
            m.addOnActiveSessionsChangedListener(sessionsListener, listenerName, main);
            listening = true;
            Status.mediaAccess = true;
            scan(m.getActiveSessions(listenerName));
            return true;
        } catch (SecurityException notGranted) {
            Status.mediaAccess = false;
            if (!warnedNoAccess && RETURN.equals(mode(svc))) {
                warnedNoAccess = true;
                Status.event("when video ends: needs notification-listener access (see README); skipped");
            }
        } catch (Exception e) {
            Status.event("when video ends: cannot watch SmartTube: " + e.getMessage());
        }
        return false;
    }

    private void scan(List<MediaController> list) {
        if (hoppedId == null) return;
        MediaController found = null;
        if (list != null) for (MediaController c : list) if (isSmartTube(c.getPackageName())) { found = c; break; }
        if (found == null) { if (mc != null) sessionGone(); return; }
        if (mc == null || !mc.getSessionToken().equals(found.getSessionToken())) attach(found);
    }

    private void attach(MediaController c) {
        detach();
        main.removeCallbacks(reattachTimeout);
        mc = c;
        cb = new MediaController.Callback() {
            @Override public void onPlaybackStateChanged(PlaybackState s) { onState(s); }
            @Override public void onMetadataChanged(MediaMetadata m) { onMeta(m); }
            @Override public void onSessionDestroyed() { sessionGone(); }
        };
        try {
            c.registerCallback(cb, main);
        } catch (Exception e) {
            mc = null; cb = null;
            return;
        }
        onMeta(c.getMetadata());
        onState(c.getPlaybackState());
    }

    private void detach() {
        if (mc != null && cb != null) try { mc.unregisterCallback(cb); } catch (Exception ignored) {}
        mc = null;
        cb = null;
    }

    // ---------------- end detection ----------------

    private void onMeta(MediaMetadata m) {
        if (hoppedId == null || m == null) return;
        String id = m.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        long d = m.getLong(MediaMetadata.METADATA_KEY_DURATION);
        if (id == null || id.isEmpty()) return;
        if (!armed) {
            // The session can still show the previous video for a moment after the hop.
            if (!id.equals(hoppedId)) return;
            armed = true;
            sawPlaying = false;
            lastState = null;
            durMs = d > 0 ? d : -1;
            main.removeCallbacks(armTimeout);
            Status.event("when video ends: following " + id + " in SmartTube (" + mode(svc) + ")");
            return;
        }
        if (id.equals(hoppedId)) { if (d > 0) durMs = d; return; }
        // SmartTube switched to another video.
        if (sawPlaying && nearEnd() && queued.remove(id)) {   // queue: the next video KikoHop queued
            hoppedId = id;
            sawPlaying = false;
            lastState = null;
            durMs = d > 0 ? d : -1;
            Status.event("when video ends: SmartTube plays queued video " + id + "; following it");
            return;
        }
        if (sawPlaying && nearEnd()) ended("SmartTube moved on to its next video " + id);
        else { Status.event("when video ends: another video was picked in SmartTube; not following it"); stop(); }
    }

    private void onState(PlaybackState s) {
        if (hoppedId == null || !armed || s == null) return;
        int st = s.getState();
        boolean wasNearEnd = sawPlaying && nearEnd();
        if (st == PlaybackState.STATE_STOPPED && sawPlaying) { ended("video finished"); return; }
        // Repeat-one: the same video jumps from its end back to the start.
        if (wasNearEnd && s.getPosition() >= 0 && s.getPosition() < NEAR_END_MS
                && (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING)) {
            ended("video finished (SmartTube started over or moved on)");
            return;
        }
        if (st == PlaybackState.STATE_PLAYING) sawPlaying = true;
        if (st != PlaybackState.STATE_NONE) lastState = s;
    }

    private void sessionGone() {
        if (mc == null) return;
        detach();
        if (hoppedId == null || !armed) return;
        if (sawPlaying && nearEnd()) { ended("SmartTube closed its player at the end"); return; }
        // Freeze the position: no session means no playback, so it must not keep extrapolating.
        if (lastState != null) {
            double pos = MediaListener.positionSec(lastState);
            lastState = new PlaybackState.Builder(lastState)
                    .setState(PlaybackState.STATE_PAUSED, pos < 0 ? 0 : (long) (pos * 1000), 0f).build();
        }
        // Closed mid-video (Back, or SmartTube restarting its player): wait briefly for a new session.
        main.removeCallbacks(reattachTimeout);
        main.postDelayed(reattachTimeout, REATTACH_MS);
    }

    private boolean nearEnd() {
        if (durMs <= 0 || lastState == null) return false;
        if (lastState.getState() == PlaybackState.STATE_STOPPED) return true;
        double pos = MediaListener.positionSec(lastState);
        return pos >= 0 && pos * 1000 >= durMs - NEAR_END_MS;
    }

    private final Runnable armTimeout = () -> {
        if (hoppedId != null && !armed) {
            Status.event("when video ends: SmartTube never reported " + hoppedId + "; not following it");
            stop();
        }
    };

    private final Runnable reattachTimeout = () -> {
        if (hoppedId != null && mc == null) {
            Status.event("when video ends: SmartTube player closed before the end; not following it");
            stop();
        }
    };

    private void ended(String why) {
        String m = mode(svc);
        stop();
        if (RETURN.equals(m)) {
            Status.event("when video ends: " + why + " → back to YouTube");
            lastAction = "Returned to YouTube";
            lastAt = System.currentTimeMillis();
            main.removeCallbacks(returnStep0);
            main.postDelayed(returnStep0, 300);   // let a closing SmartTube player settle first
        } else if (AUTOPLAY.equals(m)) {
            Status.event("when video ends: " + why + "; SmartTube continues (Autoplay)");
            lastAction = "SmartTube autoplay";
            lastAt = System.currentTimeMillis();
        }
    }

    /** Stops following: unregisters every listener. */
    private void stop() {
        main.removeCallbacks(armTimeout);
        main.removeCallbacks(reattachTimeout);
        detach();
        if (listening) {
            try {
                ((MediaSessionManager) svc.getSystemService(Context.MEDIA_SESSION_SERVICE))
                        .removeOnActiveSessionsChangedListener(sessionsListener);
            } catch (Exception ignored) {}
            listening = false;
        }
        hoppedId = null;
        queued.clear();
        armed = false;
        sawPlaying = false;
        lastState = null;
        durMs = -1;
    }

    // ---------------- going back to YouTube ----------------

    /**
     * Back from SmartTube's player is the path this app already relies on: it lands on the YouTube page
     * the user came from, with YouTube's state intact. A second Back covers an overlay (suggestions,
     * controls) eating the first. Only pressed while SmartTube is in front; if SmartTube is still in
     * front after that, YouTube's launcher intent brings its task forward instead.
     */
    private final Runnable returnStep0 = () -> returnStep(0);

    private void returnStep(int backs) {
        String fg = Status.foregroundPkg;
        if (RedirectService.YT_PKG.equals(fg)) {
            if (backs > 0) Status.event("when video ends: back in YouTube");
            return;
        }
        if (!isSmartTube(fg)) {
            Status.event("when video ends: " + fg + " is in front, not SmartTube; staying put");
            return;
        }
        if (backs < MAX_BACKS) {
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
            main.postDelayed(() -> returnStep(backs + 1), BACK_CHECK_MS);
            return;
        }
        Intent i = svc.getPackageManager().getLeanbackLaunchIntentForPackage(RedirectService.YT_PKG);
        if (i == null) i = svc.getPackageManager().getLaunchIntentForPackage(RedirectService.YT_PKG);
        if (i == null) { Status.event("when video ends: YouTube not found"); return; }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        try {
            svc.startActivity(i);
            Status.event("when video ends: opened YouTube");
        } catch (Exception e) {
            Status.event("when video ends: could not open YouTube: " + e.getMessage());
        }
    }

    // ---------------- helpers ----------------

    static boolean isSmartTube(String pkg) {
        if (pkg == null) return false;
        for (String p : RedirectService.SMARTTUBE_PKGS) if (p.equals(pkg)) return true;
        return false;
    }
}
