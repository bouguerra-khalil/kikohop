package local.yt2st;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.media.AudioManager;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;

/**
 * Runs while enabled as an accessibility service (Android starts it at boot).
 * Merges the two sources and performs the hand-off:
 *   Back on YouTube (leaves its watch page, so it stops playing) -> open SmartTube on the same video.
 */
public class RedirectService extends AccessibilityService
        implements LogWatcher.Listener, LoungeClient.Listener {

    static final String YT_PKG = "com.google.android.youtube.tv";
    static final String[] SMARTTUBE_PKGS = {
            "org.smarttube.stable", "org.smarttube.beta",
            "com.teamsmart.videomanager.tv", "com.liskovsoft.smarttubetv.beta"};

    /** After the log sees a video, wait this long for the Lounge resume position. */
    private static final long LOUNGE_WAIT_MS = 2500;
    /** Ignore further events for a video we just redirected. */
    private static final long DEDUP_MS = 8000;
    /** Positions below this start from the beginning. */
    private static final int MIN_RESUME_SEC = 5;

    private final Handler main = new Handler(Looper.getMainLooper());
    private LogWatcher logWatcher;
    private LoungeClient lounge;
    private EndOfVideo endOfVideo;   // "When video ends" (EndOfVideo.java)

    // dispatcher state (main thread only)
    private String pendingId;
    private long pendingSince;
    private double bestTime = -1;
    private Runnable pendingFire;
    private String lastFiredId;
    private long lastFiredAt;

    static volatile RedirectService instance;

    @Override protected void onServiceConnected() {
        instance = this;
        Status.serviceRunning = true;
        Status.event("service started");
        logWatcher = new LogWatcher(this, this);
        logWatcher.start();
        lounge = new LoungeClient(this, this);
        lounge.start();
        endOfVideo = new EndOfVideo(this, main);
        stQueue = new SmartTubeQueue(this, main, endOfVideo);   // playlist / cast queue → SmartTube
        Prewarm.afterServiceStart(this, main);
        // No log source (after a reboot, or lost later): retry, then open the status screen so
        // Android's log-access prompt can appear (one click restores Shorts-friendly mode).
        logGuard = new LogAccessGuard(this, main);
        logGuard.start();
        Updater.startAutoChecks(this, main);
        SelfAdb.launch(this);  // self-ADB log source (no-op until paired)
        Telemetry.init(this);
    }

    private LogAccessGuard logGuard;
    private SmartTubeQueue stQueue;
    /** The log navigation being handled (its list ID feeds "Keep playlists"). */
    private WatchUrl currentNav;

    @Override public void onDestroy() {
        PairingCodeGrabber.disarm("accessibility service stopped");   // pairgrab
        hideCover();
        instance = null;
        Status.serviceRunning = false;
        if (logGuard != null) logGuard.stop();
        Updater.stopAutoChecks(main);
        if (logWatcher != null) logWatcher.shutdown();
        if (lounge != null) lounge.shutdown();
        if (endOfVideo != null) endOfVideo.shutdown();
        if (stQueue != null) stQueue.cancel();
        SelfAdb.shutdown();
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        // pairgrab: Settings events while a pairing-code grab is armed (no-op otherwise).
        PairingCodeGrabber.onEvent(e);
        if (e.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && e.getPackageName() != null) {
            String pkg = e.getPackageName().toString();
            if (!pkg.equals(getPackageName()) && !pkg.equals("com.android.systemui")) Status.foregroundPkg = pkg;
            if (!pkg.equals(YT_PKG) && !pkg.equals(getPackageName()) && !pkg.equals("com.android.systemui")) leftYouTubeSinceKeep = true;
            if (isSmartTube(pkg)) smartTubeSeenSinceHop = true;
            else if (pkg.equals(YT_PKG) && smartTubeSeenSinceHop) backInYouTube = true;
            if (pkg.equals(YT_PKG)) Prewarm.onYouTubeInFront(this);
            if ((coverShown || mutedByUs) && isSmartTube(pkg)) {
                if (coverShown && Status.coverUntilPlaying(this) && !Boolean.FALSE.equals(Status.mediaAccess)) {
                    // Keep the loading screen until SmartTube's player reports PLAYING for the hopped video.
                    main.removeCallbacks(waitForPlayback);
                    playbackWaitStart = android.os.SystemClock.elapsedRealtime();
                    main.post(waitForPlayback);
                } else {
                    main.postDelayed(this::hideCover, 250);
                }
            } else if (coverShown && pkg.equals(YT_PKG) && smartTubeSeenSinceHop) {
                hideCover();   // user backed out of SmartTube while it was still loading
            }
        }
    }

    @Override public void onInterrupt() {}

    // ---------------- sources (called from worker threads) ----------------

    // "at" = when the selection reached KikoHop (speed stats, HopTiming.java)
    @Override public void onLogVideo(String videoId, int startSec) {
        long at = android.os.SystemClock.elapsedRealtime();
        main.post(() -> fromLog(WatchUrl.of(videoId, startSec, null, -1), at));
    }

    /** Full watch navigation (list ID, cast markers) from the log sources (WatchUrl). */
    @Override public void onLogWatch(WatchUrl w) {
        long at = android.os.SystemClock.elapsedRealtime();
        main.post(() -> fromLog(w, at));
    }

    @Override public void onLoungeVideo(String videoId, double currentTime, int state) {
        long at = android.os.SystemClock.elapsedRealtime();
        main.post(() -> fromLounge(videoId, currentTime, state, at));
    }

    // ---------------- dispatcher (main thread) ----------------

    /**
     * Duplicate filter: the same video within 8 s of a hop is an echo of that hop (YouTube logging the
     * same page twice, or the Lounge remote catching up) — unless the user already came back from
     * SmartTube to YouTube, in which case selecting it again is a real new selection.
     */
    private boolean recentlyFired(String id) {
        return id.equals(lastFiredId) && System.currentTimeMillis() - lastFiredAt < DEDUP_MS && !backInYouTube;
    }

    /** True once YouTube is in front again after SmartTube showed the last hopped video. */
    private boolean backInYouTube, smartTubeSeenSinceHop;

    private boolean youtubeInFront() {
        String fg = Status.foregroundPkg;
        return fg.equals("?") || fg.equals(YT_PKG);
    }

    private void fromLog(WatchUrl w, long at) {
        String id = w.videoId;
        if (!Status.enabled(this) || recentlyFired(id) || id.equals(pendingId) || id.equals(castCheckId) || isKept(id)) return;
        HopTiming.selected(id, at);
        String extra = w.extraKeys();
        Status.event("log: selected " + id
                + (w.listId != null && !w.listId.startsWith("RQ") ? " (list " + w.listId + ")" : "")
                + (extra != null ? " [url params: " + extra + "]" : ""));
        currentNav = w;
        clearCastCheck();
        castQueueId = null;
        String cm = CastSignals.mode(this);
        if (!CastSignals.HOP.equals(cm) && startCastCheck(w, cm)) return;
        proceedLog(w, -1, -1);
    }

    /** The usual hand-off of a log selection. seedT/seedState: Lounge position already seen (cast check), or -1. */
    private void proceedLog(WatchUrl w, double seedT, int seedState) {
        String id = w.videoId;
        int startSec = w.startSec;
        showCover(id);
        if (startSec > 0) { fire(id, startSec, "log"); return; }
        String mode = Status.resumeMode(this);
        if (Status.RESUME_OFF.equals(mode)) {
            // Default: hand over immediately. SmartTube resumes from its own saved position.
            fire(id, -1, "log");
            return;
        }
        if (Status.loungeState.startsWith("connected")) {
            // Lounge remote already connected (no log source before): wait for its resume position.
            startPending(id, "log+lounge", LOUNGE_WAIT_MS);
        } else if (LoungeClient.isPaired(this)) {
            // Connect the Lounge remote for a moment to read YouTube's resume position.
            startPending(id, "log+lounge snapshot", SNAPSHOT_WAIT_MS);
            requestSnapshot();
        } else {
            fire(id, -1, "log");
            return;
        }
        if (seedT >= 0 || seedState >= 0) {   // the cast check's snapshot already reported this video
            bestTime = seedT;
            if (seedT >= MIN_RESUME_SEC || seedState == 1) fire(id, bestTime, pendingVia);
            else if (seedState == LoungeClient.STATE_AD) fire(id, -1, pendingVia + " (ad: no resume position)");
        }
    }

    /** One snapshot covers one selection: do not ask again while it runs (fire() resets this). */
    private void requestSnapshot() {
        long now = System.currentTimeMillis();
        if (now - snapshotAskedAt < 3000) return;
        snapshotAskedAt = now;
        LoungeClient.requestSnapshot();
    }

    // ---------------- casting from phone (CastSignals.java) ----------------

    private static final long CAST_CHECK_MS = 3000, CAST_QUEUE_WAIT_MS = 3500;
    /** Cast check in progress for this video (waiting for the Lounge snapshot's loungeStatus). */
    private String castCheckId, castMode;
    private WatchUrl castNav;
    private long castSince, snapshotAskedAt, lastCastAt;
    private double castBestT = -1;
    private int castState = -1;
    /** HOP WITH QUEUE: this hop is a cast; its queue comes from the Lounge events since castQueueSince. */
    private String castQueueId;
    private long castQueueSince;
    /** KEEP IN YOUTUBE: this cast video stays in YouTube (until YouTube is left). */
    private String keptId;
    private long keptAt;
    private boolean leftYouTubeSinceKeep, warnedCastNoLounge;

    private boolean isKept(String id) {
        return id.equals(keptId) && !leftYouTubeSinceKeep && System.currentTimeMillis() - keptAt < 30 * 60_000;
    }

    /** Returns false when no cast check is possible (hop as usual). */
    private boolean startCastCheck(WatchUrl w, String mode) {
        long now = System.currentTimeMillis();
        String markers = w.castMarkers != null ? w.castMarkers : CastSignals.recentLaunchMarkers();
        if (markers != null) { onCast(w, "URL markers: " + markers, mode, now, -1, -1); return true; }
        if (!LoungeClient.isPaired(this)) {
            if (!warnedCastNoLounge) {
                warnedCastNoLounge = true;
                Status.event("casting from phone: link the YouTube remote (TV code) so KikoHop can tell casts apart; hopping as usual");
            }
            return false;
        }
        // While a kept cast session goes on, do not flash the loading screen over YouTube.
        if (!(CastSignals.KEEP.equals(mode) && now - lastCastAt < 10 * 60_000)) showCover(w.videoId);
        castCheckId = w.videoId;
        castNav = w;
        castMode = mode;
        castSince = now;
        castBestT = -1;
        castState = -1;
        if (Status.loungeState.startsWith("connected") && CastSignals.statusAt > 0) { decideCast(); return true; }
        requestSnapshot();
        main.postDelayed(castPoll, 100);
        main.postDelayed(castTimeout, CAST_CHECK_MS);
        return true;
    }

    private final Runnable castPoll = new Runnable() {
        @Override public void run() {
            if (castCheckId == null) return;
            if (CastSignals.statusSince(castSince)) { decideCast(); return; }
            main.postDelayed(this, 100);
        }
    };

    private final Runnable castTimeout = () -> {
        if (castCheckId == null) return;
        WatchUrl w = castNav;
        double t = castBestT;
        int st = castState;
        clearCastCheck();
        Status.event("cast check: no answer from the YouTube remote in time; hopping");
        proceedLog(w, t, st);
    };

    private void decideCast() {
        WatchUrl w = castNav;
        String mode = castMode;
        long since = castSince;
        double t = castBestT;
        int st = castState;
        java.util.List<String> others = CastSignals.otherRemotes;
        clearCastCheck();
        if (!others.isEmpty()) onCast(w, "phone connected: " + android.text.TextUtils.join(", ", others), mode, since, t, st);
        else { Status.event("cast check: no phone connected (remote selection)"); proceedLog(w, t, st); }
    }

    private void clearCastCheck() {
        main.removeCallbacks(castPoll);
        main.removeCallbacks(castTimeout);
        castCheckId = null;
        castNav = null;
    }

    private void onCast(WatchUrl w, String why, String mode, long since, double t, int st) {
        String id = w.videoId;
        lastCastAt = System.currentTimeMillis();
        if (CastSignals.KEEP.equals(mode)) {
            keptId = id;
            keptAt = lastCastAt;
            leftYouTubeSinceKeep = false;
            cancelPending();
            LoungeClient.endSnapshot();
            snapshotAskedAt = 0;
            hideCover();
            Status.event("cast detected (" + why + "): " + id + " stays in YouTube");
            return;
        }
        Status.event("cast detected (" + why + "): hopping " + id + " with its queue");
        showCover(id);
        castQueueId = id;
        castQueueSince = since;
        // No linked remote (cast seen from URL markers only): no Lounge queue to wait for; the URL's list is used.
        if (!LoungeClient.isPaired(this)) { fire(id, w.startSec, "cast"); return; }
        if (CastSignals.queueKnown(id, since) && (t >= MIN_RESUME_SEC || st == 1)) { fire(id, t, "cast"); return; }
        startPending(id, "cast", CAST_QUEUE_WAIT_MS);
        bestTime = t;
        if (LoungeClient.isPaired(this) && !Status.loungeState.startsWith("connected")) requestSnapshot();
    }

    // ---------------- playlist / queue → SmartTube (PlaylistQueue, SmartTubeQueue) ----------------

    /** After a hop: queue the rest of the cast queue (HOP WITH QUEUE) or of the playlist (Keep playlists). */
    private void startQueue(String id, String pkg) {
        if (stQueue == null) return;
        stQueue.onHop(pkg, id);
        boolean cast = id.equals(castQueueId);
        long since = castQueueSince;
        castQueueId = null;
        WatchUrl nav = currentNav != null && id.equals(currentNav.videoId) ? currentNav : null;
        String list;
        if (cast) {
            java.util.List<String> q = CastSignals.queueAfter(id, since);
            if (!q.isEmpty()) { stQueue.offer(id, q, "cast queue"); return; }
            list = CastSignals.listIdFor(id, since);
            if (list == null && nav != null) list = nav.listId;
            if (list == null) { Status.event("cast queue: YouTube reported no queue after " + id); return; }
        } else {
            if (!PlaylistQueue.keepPlaylists(this)) return;
            list = nav != null ? nav.listId : CastSignals.listIdFor(id, System.currentTimeMillis() - 10_000);
            if (list == null) return;
        }
        String skip = PlaylistQueue.skipReason(list);
        if (skip != null) {
            if (!skip.isEmpty()) Status.event((cast ? "cast list " : "playlist ") + list + ": not queued — " + skip);
            return;
        }
        stQueue.fetchAndOffer(id, list, cast ? "cast list" : "playlist");
    }

    /** Snapshot = token refresh (rarely) + bind + first events; YouTube needs ~1-2 s to report the position. */
    private static final long SNAPSHOT_WAIT_MS = 3000;

    private void fromLounge(String id, double t, int state, long at) {
        if (!Status.enabled(this) || recentlyFired(id) || isKept(id)) return;
        if (id.equals(castCheckId)) {   // cast check running: remember the position for later
            if (t > castBestT) castBestT = t;
            if (state >= 0) castState = state;
            return;
        }
        if (id.equals(pendingId)) {
            if (t > bestTime) bestTime = t;
            // HOP WITH QUEUE: the expanded queue comes in a later nowPlaying (~1 s after playback starts).
            boolean waitQueue = id.equals(castQueueId) && !CastSignals.queueKnown(id, castQueueSince);
            // state 1 = playing: the position is now YouTube's real start/resume point.
            if ((t >= MIN_RESUME_SEC || state == 1) && !waitQueue) fire(id, bestTime, pendingVia);
            // Ad first: the resume point only arrives after the ad, so do not wait for it.
            else if (state == LoungeClient.STATE_AD) fire(id, -1, pendingVia + " (ad: no resume position)");
            return;
        }
        // The log did not report this video (e.g. log access lost): Lounge alone triggers.
        if (!youtubeInFront()) return;
        // Casting from phone: the Lounge is connected here, so its device list is current.
        String cm = CastSignals.mode(this);
        boolean cast = !CastSignals.HOP.equals(cm) && !CastSignals.otherRemotes.isEmpty();
        if (cast) {
            lastCastAt = System.currentTimeMillis();
            String who = android.text.TextUtils.join(", ", CastSignals.otherRemotes);
            if (CastSignals.KEEP.equals(cm)) {
                keptId = id;
                keptAt = lastCastAt;
                leftYouTubeSinceKeep = false;
                Status.event("cast detected (phone connected: " + who + "): " + id + " stays in YouTube");
                return;
            }
            Status.event("cast detected (phone connected: " + who + "): hopping " + id + " with its queue");
            castQueueId = id;
            castQueueSince = 0;
        } else {
            castQueueId = null;
        }
        HopTiming.selected(id, at);
        Status.event("lounge: playing " + id + " @" + (int) t + "s (state " + state + ")");
        showCover(id);
        startPending(id, "lounge", cast ? CAST_QUEUE_WAIT_MS : LOUNGE_WAIT_MS);
        bestTime = t;
        boolean waitQueue = cast && !CastSignals.queueKnown(id, 0);
        if ((t >= MIN_RESUME_SEC || state == 1) && !waitQueue) fire(id, bestTime, "lounge");
        else if (state == LoungeClient.STATE_AD) fire(id, -1, "lounge (ad: no resume position)");
    }

    private void startPending(String id, String via, long waitMs) {
        cancelPending();
        pendingId = id;
        pendingVia = via;
        pendingSince = System.currentTimeMillis();
        bestTime = -1;
        pendingFire = () -> fire(id, bestTime, via + " (timeout)");
        main.postDelayed(pendingFire, waitMs);
    }

    private String pendingVia = "lounge";

    private void cancelPending() {
        if (pendingFire != null) main.removeCallbacks(pendingFire);
        pendingFire = null;
        pendingId = null;
    }

    private void fire(String id, double startSec, String via) {
        cancelPending();
        LoungeClient.endSnapshot();
        snapshotAskedAt = 0;
        if (recentlyFired(id)) return;
        String pkg = smartTubePackage();
        if (pkg == null) { hideCover(); Status.event("SmartTube not installed; leaving " + id + " in YouTube"); return; }
        lastFiredId = id;
        lastFiredAt = System.currentTimeMillis();
        backInYouTube = false;
        smartTubeSeenSinceHop = false;

        int t = startSec >= MIN_RESUME_SEC ? (int) Math.floor(startSec) : 0;
        String url = "https://www.youtube.com/watch?v=" + id + (t > 0 ? "&t=" + t + "s" : "");

        // 1) Leave YouTube's watch page so its player stops and Back later lands on the browse page.
        String front = frontPackage();
        if (front.equals(YT_PKG) || front.equals("?")) {
            long backAt = android.os.SystemClock.elapsedRealtime();
            performGlobalAction(GLOBAL_ACTION_BACK);
            openSmartTube(id, pkg, url, t, via);          // no waiting: SmartTube opens right away
            if (Status.logRouteAvailable()) watchLeftWatch(backAt);
            return;
        }
        Status.event("not pressing Back: front app is " + front);
        openSmartTube(id, pkg, url, t, via);
    }

    /**
     * The app really in front, read from the active window (needs canRetrieveWindowContent, which
     * KikoHop has); falls back to the last window-state event, which can be stale.
     */
    private String frontPackage() {
        try {
            android.view.accessibility.AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && root.getPackageName() != null) {
                String p = root.getPackageName().toString();
                if (!p.equals(getPackageName()) && !p.equals("com.android.systemui")) { Status.foregroundPkg = p; return p; }
            }
        } catch (Exception ignored) {}
        return Status.foregroundPkg;
    }

    private static final long LEAVE_CHECK_MS = 2500;   // YouTube can take ~1.5 s when it cold-starts

    /**
     * Safety net, off the critical path: YouTube logs a navigation when Back leaves its watch page.
     * If none arrives within 2.5 s (Back was ignored), pause YouTube's player through its media session
     * so it doesn't keep playing (often an ad) behind SmartTube.
     */
    private void watchLeftWatch(long backAt) {
        main.postDelayed(() -> {
            if (Status.ytOtherNavAt > backAt) return;                 // left the watch page: fine
            try {
                android.media.session.MediaSessionManager m = (android.media.session.MediaSessionManager)
                        getSystemService(MEDIA_SESSION_SERVICE);
                for (android.media.session.MediaController mc : m.getActiveSessions(
                        new android.content.ComponentName(this, MediaListener.class))) {
                    if (YT_PKG.equals(mc.getPackageName())) {
                        mc.getTransportControls().pause();
                        Status.event("YouTube stayed on its watch page; paused its player behind SmartTube");
                        return;
                    }
                }
                Status.event("YouTube stayed on its watch page (no player to pause)");
            } catch (Exception e) {
                Status.event("YouTube stayed on its watch page; could not pause it: " + e.getMessage());
            }
        }, LEAVE_CHECK_MS);
    }

    private void openSmartTube(String id, String pkg, String url, int t, String via) {
        // 2) Open SmartTube on the same video.
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        i.setPackage(pkg);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
            Status.redirectCount++;
            Status.lastRedirect = id + (t > 0 ? " @" + t + "s" : "") + " via " + via;
            Status.lastRedirectAt = lastFiredAt;
            Status.event("→ SmartTube " + id + (t > 0 ? " from " + t + "s" : "") + " [" + via + "]");
            Stats.recordHop(this);
            HopTiming.opened(this, id, main);   // speed stats
            AdBreaks.onHop(this, id);           // background ad-break count (if enabled)
            if (endOfVideo != null) endOfVideo.onHop(id);
            startQueue(id, pkg);   // playlist / cast queue → SmartTube's queue
        } catch (Exception e) {
            Status.event("failed to open SmartTube: " + e.getMessage());
            hideCover();
        }
    }

    // ---------------- cover: black screen + mute while switching ----------------

    private android.view.View cover;
    private HopScreen hop;   // builds the cover's view (HopScreen.java)
    private boolean coverShown, mutedByUs;
    private final Runnable coverTimeout = this::hideCover;

    /** adb preview of the hopping screen (RelayReceiver, DUMP-protected); videoId may be null. */
    void previewCover(long ms, String videoId) {
        main.post(() -> {
            smartTubeSeenSinceHop = false;   // a preview is not a hop: don't let a stale flag hide it
            showCover(videoId);
            main.removeCallbacks(coverTimeout);
            main.postDelayed(coverTimeout, ms);
        });
    }

    // ---------------- keep the loading screen until SmartTube plays ----------------

    private long playbackWaitStart;
    private final Runnable waitForPlayback = new Runnable() {
        @Override public void run() {
            if (!coverShown) return;
            android.media.session.MediaController mc = MediaListener.smartTube(RedirectService.this);
            if (Boolean.FALSE.equals(Status.mediaAccess)) { hideCover(); return; }   // no access: old behaviour
            // Measured on the TV: adding the playlist to SmartTube's queue does not restart its player,
            // so the screen drops at the first frame even while queuing continues.
            if (mc != null && MediaListener.isPlaying(mc) && hoppedVideoShown(mc)) {
                HopTiming.playing(mc);   // speed stats: first frame
                long ms = android.os.SystemClock.elapsedRealtime() - playbackWaitStart;
                Status.event("video playing in SmartTube (" + ms + " ms after it opened)");
                main.postDelayed(RedirectService.this::hideCover, 120);   // let the first frame reach the screen
                return;
            }
            main.postDelayed(this, 100);
        }
    };

    /** True if SmartTube's session shows the video we hopped (or does not report an ID at all). */
    private boolean hoppedVideoShown(android.media.session.MediaController mc) {
        android.media.MediaMetadata md = mc.getMetadata();
        String id = md == null ? null : md.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID);
        return id == null || lastFiredId == null || id.contains(lastFiredId);
    }

    private boolean isSmartTube(String pkg) {
        for (String p : SMARTTUBE_PKGS) if (p.equals(pkg)) return true;
        return false;
    }

    /** Hides YouTube's own playback/ad and silences it until SmartTube is in front. */
    private void showCover(String videoId) {
        main.removeCallbacks(coverTimeout);
        main.postDelayed(coverTimeout, Status.coverUntilPlaying(this) ? 12000 : 6000);   // safety: never leave it up
        if (coverShown && hop != null) hop.update(videoId);   // another video selected while it is up
        if (coverShown || mutedByUs) return;
        if (Status.coverEnabled(this)) try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (hop == null) hop = new HopScreen(this, main);
            cover = hop.prepare(videoId);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.OPAQUE);
            wm.addView(cover, lp);
            coverShown = true;
            hop.start();
        } catch (Exception e) {
            Status.event("cover failed: " + e.getMessage());
        }
        if (Status.muteEnabled(this)) try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (!am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
                mutedByUs = true;
            }
        } catch (Exception ignored) {}
    }

    private void hideCover() {
        main.removeCallbacks(waitForPlayback);
        main.removeCallbacks(coverTimeout);
        if (mutedByUs) {
            try {
                ((AudioManager) getSystemService(AUDIO_SERVICE))
                        .adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
            } catch (Exception ignored) {}
            mutedByUs = false;
        }
        if (coverShown) {
            if (hop != null) hop.stop();
            try { ((WindowManager) getSystemService(WINDOW_SERVICE)).removeView(cover); } catch (Exception ignored) {}
            coverShown = false;
        }
    }

    private String smartTubePackage() {
        PackageManager pm = getPackageManager();
        for (String p : SMARTTUBE_PKGS) {
            try { pm.getPackageInfo(p, 0); return p; } catch (PackageManager.NameNotFoundException ignored) {}
        }
        return null;
    }
}
