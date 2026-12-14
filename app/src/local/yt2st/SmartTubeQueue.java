package local.yt2st;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;

import java.util.ArrayList;
import java.util.List;

/**
 * Appends videos to SmartTube's playback queue after a hop, with SmartTube's `add_to_queue` intent
 * extra (SplashPresenter, SmartTube ≥ 32.70 = versionCode 2460):
 *   VIEW https://www.youtube.com/watch?v=ID  + boolean extra add_to_queue=true
 * SmartTube only queues when its player already shows a video ("playbackPresenter.getView() != null
 * && getVideo() != null"); otherwise it OPENS the video, replacing ours. So nothing is sent until
 * SmartTube's media session reports the hopped video (needs the notification-listener grant, the same
 * one "When video ends" uses), and the check is repeated before every intent. Older SmartTube
 * versions ignore the extra and would open each video: they are skipped.
 * FLAG_ACTIVITY_NO_USER_ACTION keeps SmartTube's player from treating it as "user left"
 * (PlaybackActivity.onUserLeaveHint → PIP/background mode).
 * Main thread only.
 */
final class SmartTubeQueue {

    static final long MIN_SMARTTUBE_VERSION = 2460;
    /** Give up if SmartTube does not show the hopped video within this time. */
    private static final long PLAYER_WAIT_MS = 30_000;
    private static final long POLL_MS = 200, SEND_GAP_MS = 150;
    /** SmartTube's player may restart after the burst (its activity is briefly covered): keep the cover up this long. */
    private static final long SETTLE_MS = 1500;
    /** A playlist fetch may hold the loading screen at most this long after the hop. */
    private static final long FETCH_HOLD_MS = 3000;

    private final Context ctx;
    private final Handler main;
    private final EndOfVideo endOfVideo;

    private String pkg, hoppedId, source;
    private List<String> pending;
    private int sent;
    private long deadline, busyUntil, fetchHoldUntil;
    private int generation;
    private boolean sawSmartTube;

    SmartTubeQueue(Context ctx, Handler main, EndOfVideo endOfVideo) {
        this.ctx = ctx;
        this.main = main;
        this.endOfVideo = endOfVideo;
    }

    /** A new hop: forget anything queued for the previous one. */
    void onHop(String pkg, String id) {
        cancel();
        generation++;
        this.pkg = pkg;
        this.hoppedId = id;
        sawSmartTube = false;
    }

    /** True while KikoHop is about to queue (the hopping screen should stay up). */
    boolean busy() {
        long now = System.currentTimeMillis();
        return pending != null || now < busyUntil || now < fetchHoldUntil;
    }

    /** Why queuing cannot work right now, or null. */
    String unavailableReason() {
        if (pkg == null) return "SmartTube not found";
        if (Boolean.FALSE.equals(Status.mediaAccess) || !mediaAccess())
            return "needs notification-listener access (see README: When video ends)";
        long v = versionCode(pkg);
        if (v >= 0 && v < MIN_SMARTTUBE_VERSION) return "SmartTube " + versionName(pkg) + " is too old (needs 32.70+)";
        return null;
    }

    /** Fetches {@code listId} in the background, then queues the videos after the hopped one. */
    void fetchAndOffer(String forId, String listId, String what) {
        String why = unavailableReason();
        if (why != null) { warnOnce(what + " " + listId + ": not queued — ", why); return; }
        int gen = generation;
        fetchHoldUntil = System.currentTimeMillis() + FETCH_HOLD_MS;
        Thread t = new Thread(() -> {
            List<String> ids;
            String err = null;
            try { ids = PlaylistQueue.fetchAfter(forId, listId); }
            catch (Exception e) { ids = new ArrayList<>(); err = e.getMessage(); }
            final List<String> got = ids;
            final String error = err;
            main.post(() -> {
                if (gen != generation) return;          // another hop happened meanwhile
                fetchHoldUntil = 0;
                if (error != null) Status.event(what + " " + listId + ": fetch failed (" + error + ")");
                else if (got.isEmpty()) Status.event(what + " " + listId + ": nothing after " + forId + " (private, unknown or last item)");
                else offer(forId, got, what + " " + listId);
            });
        }, "yt2st-playlist");
        t.setDaemon(true);
        t.start();
    }

    /** Queues these videos after the hopped one, once SmartTube's player shows it. */
    void offer(String forId, List<String> ids, String what) {
        if (ids == null || ids.isEmpty() || !forId.equals(hoppedId)) return;
        String why = unavailableReason();
        if (why != null) { warnOnce(what + ": not queued — ", why); return; }
        main.removeCallbacks(poll);
        List<String> list = new ArrayList<>(ids);
        if (list.size() > PlaylistQueue.MAX_QUEUE) list = list.subList(0, PlaylistQueue.MAX_QUEUE);
        pending = list;
        sent = 0;
        source = what;
        deadline = System.currentTimeMillis() + PLAYER_WAIT_MS;
        Status.event(what + ": " + list.size() + " video(s) to queue after " + forId);
        main.post(poll);
    }

    private String lastWarning;

    /** The same missing permission / old version is reported once, not on every hop. */
    private void warnOnce(String prefix, String why) {
        if (why.equals(lastWarning)) return;
        lastWarning = why;
        Status.event(prefix + why);
    }

    void cancel() {
        main.removeCallbacks(poll);
        main.removeCallbacks(sendNext);
        pending = null;
        fetchHoldUntil = 0;
    }

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (pending == null) return;
            if (System.currentTimeMillis() > deadline) {
                Status.event("queue: SmartTube never showed " + hoppedId + "; dropped " + source);
                cancel();
                return;
            }
            // The user went back to YouTube (after SmartTube came up) before it played: drop it.
            String fg = Status.foregroundPkg;
            if (EndOfVideo.isSmartTube(fg)) sawSmartTube = true;
            else if (sawSmartTube && RedirectService.YT_PKG.equals(fg)) {
                Status.event("queue: back in YouTube; dropped " + source);
                cancel();
                return;
            }
            if (playerShowsHopped()) { main.post(sendNext); return; }
            main.postDelayed(this, POLL_MS);
        }
    };

    private final Runnable sendNext = new Runnable() {
        @Override public void run() {
            if (pending == null) return;
            if (sent >= pending.size()) {
                Status.event("queue: added " + sent + " video(s) to SmartTube's queue [" + source + "]");
                if (endOfVideo != null) endOfVideo.setQueue(pending);
                pending = null;
                busyUntil = System.currentTimeMillis() + SETTLE_MS;
                return;
            }
            // Re-check before every intent: without a player SmartTube would open the video instead.
            if (!playerShowsHopped() && !playerShowsQueued()) {
                Status.event("queue: SmartTube's player is gone; stopped after " + sent + " video(s)");
                if (endOfVideo != null && sent > 0) endOfVideo.setQueue(pending.subList(0, sent));
                pending = null;
                return;
            }
            String id = pending.get(sent++);
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=" + id));
            i.setPackage(pkg);
            i.putExtra("add_to_queue", true);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_USER_ACTION | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            try {
                ctx.startActivity(i);
            } catch (Exception e) {
                Status.event("queue: could not send " + id + ": " + e.getMessage());
                pending = null;
                return;
            }
            main.postDelayed(this, SEND_GAP_MS);
        }
    };

    private String sessionVideoId() {
        MediaController mc = MediaListener.smartTube(ctx);
        MediaMetadata md = mc == null ? null : mc.getMetadata();
        return md == null ? null : md.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
    }

    private boolean playerShowsHopped() {
        String id = sessionVideoId();
        return id != null && hoppedId != null && id.contains(hoppedId);
    }

    /** SmartTube may already have moved on to a queued video (short hopped video). */
    private boolean playerShowsQueued() {
        String id = sessionVideoId();
        if (id == null || pending == null) return false;
        for (String q : pending) if (id.contains(q)) return true;
        return false;
    }

    private boolean mediaAccess() {
        MediaListener.smartTube(ctx);   // sets Status.mediaAccess
        return !Boolean.FALSE.equals(Status.mediaAccess);
    }

    private long versionCode(String p) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(p, 0);
            return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) { return -1; }
    }

    private String versionName(String p) {
        try { return ctx.getPackageManager().getPackageInfo(p, 0).versionName; } catch (Exception e) { return "?"; }
    }
}
