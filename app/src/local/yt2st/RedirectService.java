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
        Prewarm.afterServiceStart(this, main);
        // No log source (after a reboot, or lost later): retry, then open the status screen so
        // Android's log-access prompt can appear (one click restores Shorts-friendly mode).
        logGuard = new LogAccessGuard(this, main);
        logGuard.start();
        Updater.startAutoChecks(this, main);
        SelfAdb.launch(this);  // self-ADB log source (no-op until paired)
    }

    private LogAccessGuard logGuard;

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
        SelfAdb.shutdown();
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        // pairgrab: Settings events while a pairing-code grab is armed (no-op otherwise).
        PairingCodeGrabber.onEvent(e);
        if (e.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && e.getPackageName() != null) {
            String pkg = e.getPackageName().toString();
            if (!pkg.equals(getPackageName()) && !pkg.equals("com.android.systemui")) Status.foregroundPkg = pkg;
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
        main.post(() -> fromLog(videoId, startSec, at));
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

    private void fromLog(String id, int startSec, long at) {
        if (!Status.enabled(this) || recentlyFired(id) || id.equals(pendingId)) return;
        HopTiming.selected(id, at);
        Status.event("log: selected " + id);
        showCover();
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
            LoungeClient.requestSnapshot();
        } else {
            fire(id, -1, "log");
        }
    }

    /** Snapshot = token refresh (rarely) + bind + first events; YouTube needs ~1-2 s to report the position. */
    private static final long SNAPSHOT_WAIT_MS = 3000;

    private void fromLounge(String id, double t, int state, long at) {
        if (!Status.enabled(this) || recentlyFired(id)) return;
        if (id.equals(pendingId)) {
            if (t > bestTime) bestTime = t;
            // state 1 = playing: the position is now YouTube's real start/resume point.
            if (t >= MIN_RESUME_SEC || state == 1) fire(id, bestTime, pendingVia);
            // Ad first: the resume point only arrives after the ad, so do not wait for it.
            else if (state == LoungeClient.STATE_AD) fire(id, -1, pendingVia + " (ad: no resume position)");
            return;
        }
        // The log did not report this video (e.g. log access lost): Lounge alone triggers.
        if (!youtubeInFront()) return;
        HopTiming.selected(id, at);
        Status.event("lounge: playing " + id + " @" + (int) t + "s (state " + state + ")");
        showCover();
        startPending(id, "lounge", LOUNGE_WAIT_MS);
        bestTime = t;
        if (t >= MIN_RESUME_SEC || state == 1) fire(id, bestTime, "lounge");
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
        if (Status.foregroundPkg.equals(YT_PKG) || Status.foregroundPkg.equals("?")) {
            performGlobalAction(GLOBAL_ACTION_BACK);
        }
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
        } catch (Exception e) {
            Status.event("failed to open SmartTube: " + e.getMessage());
            hideCover();
        }
    }

    // ---------------- cover: black screen + mute while switching ----------------

    private FrameLayout cover;
    private LoadingRing ring;
    private boolean coverShown, mutedByUs;
    private final Runnable coverTimeout = this::hideCover;

    /** adb preview of the hopping screen (RelayReceiver, DUMP-protected). */
    void previewCover(long ms) {
        main.post(() -> {
            showCover();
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
    private void showCover() {
        main.removeCallbacks(coverTimeout);
        main.postDelayed(coverTimeout, Status.coverUntilPlaying(this) ? 12000 : 6000);   // safety: never leave it up
        if (coverShown || mutedByUs) return;
        if (Status.coverEnabled(this)) try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (cover == null) {
                cover = new FrameLayout(this);
                cover.setBackground(new android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                        new int[]{0xFF17130C, 0xFF0B0B0D, 0xFF0B0B0D}));
                float d = getResources().getDisplayMetrics().density;
                android.widget.LinearLayout col = new android.widget.LinearLayout(this);
                col.setOrientation(android.widget.LinearLayout.VERTICAL);
                col.setGravity(Gravity.CENTER);
                // logo inside an animated gold loading ring
                FrameLayout ringBox = new FrameLayout(this);
                ring = new LoadingRing(this);
                ringBox.addView(ring, new FrameLayout.LayoutParams((int) (196 * d), (int) (196 * d), Gravity.CENTER));
                android.widget.ImageView logo = new android.widget.ImageView(this);
                logo.setImageResource(R.drawable.kikohop_icon);
                ringBox.addView(logo, new FrameLayout.LayoutParams((int) (128 * d), (int) (128 * d), Gravity.CENTER));
                col.addView(ringBox, new android.widget.LinearLayout.LayoutParams((int) (196 * d), (int) (196 * d)));
                TextView name = new TextView(this);
                name.setText("KikoHop");
                name.setTextColor(0xFFF3E2A9);
                name.setTextSize(30);
                name.setLetterSpacing(0.04f);
                name.setGravity(Gravity.CENTER);
                name.setTextAlignment(android.view.View.TEXT_ALIGNMENT_CENTER);
                name.setTypeface(android.graphics.Typeface.create("serif", android.graphics.Typeface.BOLD));
                name.setPadding(0, (int) (18 * d), 0, (int) (4 * d));
                col.addView(name, new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));
                TextView tv = new TextView(this);
                tv.setText("Opening in SmartTube…");
                tv.setTextColor(0xFF9C978C);
                tv.setTextSize(15);
                tv.setLetterSpacing(0.08f);
                tv.setGravity(Gravity.CENTER);
                tv.setTextAlignment(android.view.View.TEXT_ALIGNMENT_CENTER);
                col.addView(tv, new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));
                cover.addView(col, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            }
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.OPAQUE);
            wm.addView(cover, lp);
            coverShown = true;
            if (ring != null) ring.start();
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
            if (ring != null) ring.stop();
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
