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
        SelfAdb.launch(this);  // self-ADB log source (no-op until paired)
        // After a reboot no log source exists: show the status screen once so Android's
        // log-access prompt can appear (one click restores Shorts-friendly mode).
        main.postDelayed(new Runnable() { @Override public void run() {
            if (Status.logRouteAvailable()) return;
            // self-ADB is paired but still connecting (Wi-Fi/adbd come up late after boot): wait for it.
            if (SelfAdb.startingUp(RedirectService.this)) { main.postDelayed(this, 5000); return; }
            Status.event("no log source: opening status screen for the log-access prompt");
            Intent i = new Intent(RedirectService.this, MainActivity.class).putExtra("boot", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try { startActivity(i); } catch (Exception e) { Status.event("could not open status screen: " + e.getMessage()); }
        }}, 20000);
    }

    @Override public void onDestroy() {
        hidePrompt();
        hideCover();
        instance = null;
        Status.serviceRunning = false;
        if (logWatcher != null) logWatcher.shutdown();
        if (lounge != null) lounge.shutdown();
        SelfAdb.shutdown();
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && e.getPackageName() != null) {
            String pkg = e.getPackageName().toString();
            if (!pkg.equals(getPackageName()) && !pkg.equals("com.android.systemui")) Status.foregroundPkg = pkg;
            if ((coverShown || mutedByUs) && isSmartTube(pkg)) main.postDelayed(this::hideCover, 250);
        }
    }

    @Override public void onInterrupt() {}

    // ---------------- sources (called from worker threads) ----------------

    @Override public void onLogVideo(String videoId, int startSec) {
        main.post(() -> fromLog(videoId, startSec));
    }

    @Override public void onLoungeVideo(String videoId, double currentTime, int state) {
        main.post(() -> fromLounge(videoId, currentTime, state));
    }

    // ---------------- dispatcher (main thread) ----------------

    private boolean recentlyFired(String id) {
        return id.equals(lastFiredId) && System.currentTimeMillis() - lastFiredAt < DEDUP_MS;
    }

    private boolean youtubeInFront() {
        String fg = Status.foregroundPkg;
        return fg.equals("?") || fg.equals(YT_PKG);
    }

    private void fromLog(String id, int startSec) {
        if (!Status.enabled(this) || recentlyFired(id) || id.equals(pendingId)) return;
        Status.event("log: selected " + id);
        showCover();
        if (startSec > 0) { fire(id, startSec, "log"); return; }
        String mode = Status.resumeMode(this);
        if (Status.RESUME_OFF.equals(mode)) {
            // Default: hand over immediately. SmartTube resumes from its own saved position.
            fire(id, -1, "log");
            return;
        }
        if (Status.RESUME_ASYNC.equals(mode)) {
            if (LoungeClient.isPaired(this) && !Status.loungeState.startsWith("connected")) startAsync(id);
            else fire(id, -1, "log");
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

    private void fromLounge(String id, double t, int state) {
        if (id.equals(asyncId) && asyncYt < 0) {
            if (t >= MIN_RESUME_SEC) { asyncYt = t; LoungeClient.endSnapshot(); }
            else if (state == 1 || state == LoungeClient.STATE_AD) { asyncYt = 0; LoungeClient.endSnapshot(); }
            return;
        }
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

    private void fire(String id, double startSec, String via) { fire(id, startSec, via, true); }

    /** @param leaveYouTube press Back on YouTube and end any snapshot (false in async mode). */
    private void fire(String id, double startSec, String via, boolean leaveYouTube) {
        cancelPending();
        if (leaveYouTube) LoungeClient.endSnapshot();
        if (recentlyFired(id)) return;
        String pkg = smartTubePackage();
        if (pkg == null) { hideCover(); Status.event("SmartTube not installed; leaving " + id + " in YouTube"); return; }
        lastFiredId = id;
        lastFiredAt = System.currentTimeMillis();

        int t = startSec >= MIN_RESUME_SEC ? (int) Math.floor(startSec) : 0;
        String url = "https://www.youtube.com/watch?v=" + id + (t > 0 ? "&t=" + t + "s" : "");

        // 1) Leave YouTube's watch page so its player stops and Back later lands on the browse page.
        if (leaveYouTube && (Status.foregroundPkg.equals(YT_PKG) || Status.foregroundPkg.equals("?"))) {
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
        } catch (Exception e) {
            Status.event("failed to open SmartTube: " + e.getMessage());
            hideCover();
        }
    }

    // ---------------- async resume: hop now, offer YouTube's position later ----------------

    private static final long ASYNC_SNAPSHOT_MS = 8000, ASYNC_MAX_MS = 25000;
    private static final int PROMPT_TOLERANCE_SEC = 30, PROMPT_SECONDS = 15;
    private String asyncId;
    private double asyncYt = -1;      // YouTube's resume position; 0 = none/fresh; -1 = not known yet
    private long asyncSince;

    private void startAsync(String id) {
        fire(id, -1, "log (async resume)", false);   // SmartTube opens now; YouTube keeps loading underneath
        asyncId = id;
        asyncYt = -1;
        asyncSince = System.currentTimeMillis();
        LoungeClient.requestSnapshot(true, ASYNC_SNAPSHOT_MS);   // read position, then stopVideo on YouTube
        main.removeCallbacks(asyncTick);
        main.postDelayed(asyncTick, 500);
    }

    private final Runnable asyncTick = new Runnable() {
        @Override public void run() {
            if (asyncId == null) return;
            long age = System.currentTimeMillis() - asyncSince;
            if (asyncYt == 0 || age > ASYNC_MAX_MS) { finishAsync(asyncYt == 0 ? "no YouTube position" : "timed out"); return; }
            android.media.session.MediaController mc = MediaListener.smartTube(RedirectService.this);
            if (asyncYt > 0 && MediaListener.isPlaying(mc)) {
                double st = MediaListener.positionSec(mc);
                if (st >= 0 && Math.abs(asyncYt - st) > PROMPT_TOLERANCE_SEC) {
                    Status.event("async: YouTube " + fmt(asyncYt) + " vs SmartTube " + fmt(st) + " → asking");
                    showResumePrompt(asyncYt, st);
                    finishAsync(null);
                } else {
                    finishAsync("positions match (YouTube " + fmt(asyncYt) + ", SmartTube " + fmt(st) + ")");
                }
                return;
            }
            main.postDelayed(this, 300);
        }
    };

    private void finishAsync(String why) {
        if (why != null) Status.event("async: " + why);
        asyncId = null;
        main.removeCallbacks(asyncTick);
    }

    private static String fmt(double sec) {
        int s = (int) sec;
        return s >= 3600 ? String.format(java.util.Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                         : String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60);
    }

    // ---------------- resume prompt overlay (over SmartTube, playback continues) ----------------

    private android.widget.LinearLayout prompt;
    private int promptLeft;
    private TextView promptKeep;
    private final Runnable promptCountdown = new Runnable() {
        @Override public void run() {
            if (prompt == null) return;
            if (--promptLeft <= 0) { hidePrompt(); return; }
            promptKeep.setText("Keep watching  (" + promptLeft + ")");
            main.postDelayed(this, 1000);
        }
    };

    private void showResumePrompt(double ytSec, double stSec) {
        hidePrompt();
        float d = getResources().getDisplayMetrics().density;
        android.widget.LinearLayout card = new android.widget.LinearLayout(this);
        card.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding((int) (20 * d), (int) (16 * d), (int) (20 * d), (int) (16 * d));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(0xF0141210);
        bg.setCornerRadius(18 * d);
        bg.setStroke((int) (1.5f * d), 0xFFD4AF37);
        card.setBackground(bg);

        android.widget.ImageView logo = new android.widget.ImageView(this);
        logo.setImageResource(R.drawable.kikohop_icon);
        card.addView(logo, new android.widget.LinearLayout.LayoutParams((int) (52 * d), (int) (52 * d)));

        android.widget.LinearLayout col = new android.widget.LinearLayout(this);
        col.setOrientation(android.widget.LinearLayout.VERTICAL);
        col.setPadding((int) (16 * d), 0, (int) (20 * d), 0);
        TextView t1 = new TextView(this);
        t1.setText("YouTube left off at " + fmt(ytSec));
        t1.setTextColor(0xFFF3E2A9);
        t1.setTextSize(18);
        t1.setTypeface(android.graphics.Typeface.create("serif", android.graphics.Typeface.BOLD));
        TextView t2 = new TextView(this);
        t2.setText("You're at " + fmt(stSec) + " in SmartTube");
        t2.setTextColor(0xFF9C978C);
        t2.setTextSize(13);
        col.addView(t1);
        col.addView(t2);
        card.addView(col);

        TextView jump = promptButton("Jump to " + fmt(ytSec), d);
        promptKeep = promptButton("Keep watching  (" + PROMPT_SECONDS + ")", d);
        jump.setOnClickListener(v -> { hidePrompt(); seekSmartTube(ytSec); });
        promptKeep.setOnClickListener(v -> { hidePrompt(); Status.event("async: kept SmartTube position"); });
        android.view.View.OnKeyListener back = (v, code, ev) -> {
            if (code == android.view.KeyEvent.KEYCODE_BACK && ev.getAction() == android.view.KeyEvent.ACTION_UP) { hidePrompt(); return true; }
            return code == android.view.KeyEvent.KEYCODE_BACK;
        };
        jump.setOnKeyListener(back);
        promptKeep.setOnKeyListener(back);
        card.addView(jump);
        android.view.View gap = new android.view.View(this);
        card.addView(gap, new android.widget.LinearLayout.LayoutParams((int) (10 * d), 1));
        card.addView(promptKeep);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.y = (int) (48 * d);
        try {
            ((WindowManager) getSystemService(WINDOW_SERVICE)).addView(card, lp);
            prompt = card;
            jump.requestFocus();
            promptLeft = PROMPT_SECONDS;
            main.postDelayed(promptCountdown, 1000);
        } catch (Exception e) {
            Status.event("prompt failed: " + e.getMessage());
        }
    }

    private TextView promptButton(String label, float d) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextSize(15);
        b.setTextColor(0xFFEDEAE3);
        b.setGravity(Gravity.CENTER);
        b.setPadding((int) (18 * d), (int) (10 * d), (int) (18 * d), (int) (10 * d));
        b.setFocusable(true);
        b.setClickable(true);
        android.graphics.drawable.StateListDrawable s = new android.graphics.drawable.StateListDrawable();
        android.graphics.drawable.GradientDrawable on = new android.graphics.drawable.GradientDrawable();
        on.setColor(0xFFD4AF37); on.setCornerRadius(40 * d);
        android.graphics.drawable.GradientDrawable off = new android.graphics.drawable.GradientDrawable();
        off.setColor(0xFF221F19); off.setCornerRadius(40 * d); off.setStroke((int) d, 0xFF4A463E);
        s.addState(new int[]{android.R.attr.state_focused}, on);
        s.addState(new int[]{}, off);
        b.setBackground(s);
        b.setOnFocusChangeListener((v, f) -> ((TextView) v).setTextColor(f ? 0xFF0B0B0D : 0xFFEDEAE3));
        return b;
    }

    private void hidePrompt() {
        main.removeCallbacks(promptCountdown);
        if (prompt != null) {
            try { ((WindowManager) getSystemService(WINDOW_SERVICE)).removeView(prompt); } catch (Exception ignored) {}
            prompt = null;
        }
    }

    /** Instant seek through SmartTube's media session; falls back to reopening the video at that time. */
    private void seekSmartTube(double sec) {
        android.media.session.MediaController mc = MediaListener.smartTube(this);
        if (mc != null) {
            mc.getTransportControls().seekTo((long) (sec * 1000));
            Status.event("async: jumped to " + fmt(sec));
            return;
        }
        String pkg = smartTubePackage();
        if (pkg == null || lastFiredId == null) return;
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=" + lastFiredId + "&t=" + (int) sec + "s"));
        i.setPackage(pkg);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { startActivity(i); Status.event("async: reopened at " + fmt(sec)); } catch (Exception ignored) {}
    }

    // ---------------- cover: black screen + mute while switching ----------------

    private FrameLayout cover;
    private boolean coverShown, mutedByUs;
    private final Runnable coverTimeout = this::hideCover;

    private boolean isSmartTube(String pkg) {
        for (String p : SMARTTUBE_PKGS) if (p.equals(pkg)) return true;
        return false;
    }

    /** Hides YouTube's own playback/ad and silences it until SmartTube is in front. */
    private void showCover() {
        main.removeCallbacks(coverTimeout);
        main.postDelayed(coverTimeout, 6000);              // safety: never leave it up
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
                col.setGravity(Gravity.CENTER_HORIZONTAL);
                android.widget.ImageView logo = new android.widget.ImageView(this);
                logo.setImageResource(R.drawable.kikohop_icon);
                col.addView(logo, new android.widget.LinearLayout.LayoutParams((int) (120 * d), (int) (120 * d)));
                TextView name = new TextView(this);
                name.setText("KikoHop");
                name.setTextColor(0xFFF3E2A9);
                name.setTextSize(30);
                name.setLetterSpacing(0.04f);
                name.setTypeface(android.graphics.Typeface.create("serif", android.graphics.Typeface.BOLD));
                name.setPadding(0, (int) (14 * d), 0, (int) (4 * d));
                col.addView(name);
                TextView tv = new TextView(this);
                tv.setText("Opening in SmartTube…");
                tv.setTextColor(0xFF9C978C);
                tv.setTextSize(15);
                tv.setLetterSpacing(0.08f);
                col.addView(tv);
                cover.addView(col, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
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
        main.removeCallbacks(coverTimeout);
        if (mutedByUs) {
            try {
                ((AudioManager) getSystemService(AUDIO_SERVICE))
                        .adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
            } catch (Exception ignored) {}
            mutedByUs = false;
        }
        if (coverShown) {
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
