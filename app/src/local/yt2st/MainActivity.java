package local.yt2st;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * KikoHop control screen (TV, D-pad friendly): status cards, switch rows, actions, recent activity.
 * Pairing from adb: am start -n local.yt2st/.MainActivity --es pair 123456789012
 */
public class MainActivity extends Activity {

    // ---- palette ----
    private static final int BG = 0xFF0B0B0D, CARD = 0xFF16161A, CARD_FOCUS = 0xFF241F15, LINE = 0xFF2B2720;
    private static final int GOLD = 0xFFD4AF37, GOLD_LIGHT = 0xFFF3E2A9, TEXT = 0xFFEDEAE3, SUB = 0xFF9C978C;
    private static final int GREEN = 0xFF4CD07D, AMBER = 0xFFE8B04B, RED = 0xFFE5534B;

    private final Handler h = new Handler(Looper.getMainLooper());
    private TextView badge, events;
    private StatusCard cService, cDetect, cLounge, cWifi, cLast;
    private StatusCard cSelfAdb;   // self-ADB
    private EditText adbCode;      // self-ADB pairing code
    private SwitchRow sRedirect, sResume, sEnd, sPrewarm, sCover, sUntilPlay, sAutoUpd, sMute;
    private SwitchRow sKeepPl, sCast;   // playlists / casting from phone
    private TextView wifiAction;
    private TextView pairGrabView;   // pairing-code grab result (PairingCodeGrabber)
    private EditText code;
    // slow-mode banner (LogAccessGuard) and in-app updates (Updater)
    private TextView slowBanner, updPill, updTitle, updValue;

    private final Runnable refresh = new Runnable() {
        @Override public void run() { render(); h.postDelayed(this, 500); }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().getDecorView().setBackgroundColor(BG);

        LinearLayout root = vertical();
        root.setPadding(dp(40), dp(28), dp(40), dp(28));
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xFF141210, BG, BG}));

        // ---------- header ----------
        LinearLayout header = horizontal();
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.kikohop_icon);
        header.addView(logo, new LinearLayout.LayoutParams(dp(64), dp(64)));
        LinearLayout titles = vertical();
        titles.setPadding(dp(18), 0, 0, 0);
        TextView title = text("KikoHop", 34, GOLD_LIGHT, Typeface.create("serif", Typeface.BOLD));
        title.setLetterSpacing(0.04f);
        titles.addView(title);
        titles.addView(text("YouTube to browse  ·  SmartTube to watch", 15, SUB, Typeface.create("sans-serif-light", Typeface.NORMAL)));
        header.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        updPill = pill("", () -> Updater.install(this));
        updPill.setTextColor(BG);
        updPill.setBackground(focusable(GOLD, 0xFFF3D36B, 40));
        updPill.setVisibility(View.GONE);
        header.addView(updPill);
        badge = text("", 15, BG, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        badge.setPadding(dp(18), dp(8), dp(18), dp(8));
        header.addView(badge);
        TextView refreshBtn = pill("⟳", () -> { render(); android.widget.Toast.makeText(this, "Status refreshed", android.widget.Toast.LENGTH_SHORT).show(); });
        refreshBtn.setTextSize(18);
        header.addView(refreshBtn);
        root.addView(header);
        root.addView(goldRule(), lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(1), 0, dp(18), 0, dp(18)));

        // ---------- slow-mode banner (no log source) ----------
        slowBanner = text("", 16, BG, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        slowBanner.setPadding(dp(20), dp(12), dp(20), dp(12));
        slowBanner.setFocusable(true);
        slowBanner.setClickable(true);
        slowBanner.setBackground(focusable(AMBER, 0xFFF2C76E, 14));
        slowBanner.setOnClickListener(v -> askForLogAccess());
        slowBanner.setVisibility(View.GONE);
        root.addView(slowBanner, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(8)));

        // ---------- body: status | settings ----------
        LinearLayout body = horizontal();
        LinearLayout left = vertical(), right = vertical();
        body.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        View gap = new View(this);
        body.addView(gap, new LinearLayout.LayoutParams(dp(28), 1));
        body.addView(right, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(body);

        left.addView(section("STATUS"));
        cService = new StatusCard(left, "Redirect service");
        cDetect = new StatusCard(left, "Video detection");
        cSelfAdb = new StatusCard(left, "Self-ADB (TV's own wireless debugging)");
        cLounge = new StatusCard(left, "YouTube remote (Lounge)");
        cWifi = new StatusCard(left, "Wireless debugging");
        cLast = new StatusCard(left, "Hops");

        right.addView(section("SETTINGS"));
        sRedirect = new SwitchRow(right, "Hop to SmartTube", "Play selected YouTube videos in SmartTube",
                () -> Status.setEnabled(this, !Status.enabled(this)));
        sResume = new SwitchRow(right, "Resume from YouTube", "",
                () -> Status.setResumeMode(this, Status.nextResumeMode(Status.resumeMode(this))));
        sEnd = new SwitchRow(right, "When video ends", "",
                () -> EndOfVideo.setMode(this, EndOfVideo.next(EndOfVideo.mode(this))));
        sKeepPl = new SwitchRow(right, "Keep playlists", "",
                () -> PlaylistQueue.setKeepPlaylists(this, !PlaylistQueue.keepPlaylists(this)));
        sCast = new SwitchRow(right, "Casting from phone", "",
                () -> CastSignals.setMode(this, CastSignals.next(CastSignals.mode(this))));
        sPrewarm = new SwitchRow(right, "Pre-warm SmartTube", "Start SmartTube in the background (nothing shown) so hops open faster",
                () -> Prewarm.setEnabled(this, !Prewarm.enabled(this)));
        sCover = new SwitchRow(right, "Black screen while hopping", "Hide YouTube's player during the switch",
                () -> Status.setCoverEnabled(this, !Status.coverEnabled(this)));
        sAutoUpd = new SwitchRow(right, "Auto-update", "Install new KikoHop versions by itself when you're not watching",
                () -> Status.setAutoUpdate(this, !Status.autoUpdate(this)));
        sUntilPlay = new SwitchRow(right, "Loading screen until video plays", "Keep KikoHop's screen up instead of SmartTube's spinner",
                () -> Status.setCoverUntilPlaying(this, !Status.coverUntilPlaying(this)));
        sMute = new SwitchRow(right, "Mute while hopping", "Silence YouTube's player or ad during the switch",
                () -> Status.setMuteEnabled(this, !Status.muteEnabled(this)));

        right.addView(section("ACTIONS"));
        wifiAction = actionRow(right, "Wireless debugging", "", this::wirelessDebugging);
        // pairgrab: long-press OK = open Wireless debugging > "Pair device with pairing code" and read the code.
        ((View) wifiAction.getParent()).setOnLongClickListener(v -> { pairingCodeGrab(); return true; });
        pairGrabView = text("", 13, GOLD_LIGHT, Typeface.create("sans-serif", Typeface.NORMAL));
        pairGrabView.setPadding(dp(16), 0, dp(16), dp(8));
        pairGrabView.setVisibility(View.GONE);
        right.addView(pairGrabView);
        actionRow(right, "Accessibility settings", "Where KikoHop's service is switched on",
                () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        updValue = actionRow(right, "Check for updates", "", () -> {
            if (Updater.updateAvailable(this)) Updater.install(this); else Updater.checkNow(this, true);
            render();
        });
        updValue.setMaxWidth(dp(240));
        updValue.setSingleLine(true);
        updValue.setEllipsize(android.text.TextUtils.TruncateAt.END);
        updTitle = (TextView) ((LinearLayout) updValue.getParent()).getChildAt(0);

        // pairing card
        LinearLayout pairCard = horizontal();
        pairCard.setGravity(Gravity.CENTER_VERTICAL);
        pairCard.setPadding(dp(16), dp(10), dp(10), dp(10));
        pairCard.setBackground(rounded(CARD, LINE, 1, 14));
        code = new EditText(this);
        code.setHint("TV code  (YouTube › Settings › Link with TV code)");
        code.setInputType(InputType.TYPE_CLASS_NUMBER);
        code.setTextColor(TEXT);
        code.setHintTextColor(SUB);
        code.setTextSize(14);
        code.setBackground(focusable(0x00000000, 0xFF1D1B17, 10));
        code.setPadding(dp(10), dp(8), dp(10), dp(8));
        pairCard.addView(code, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        pairCard.addView(pill("Pair", () -> pair(code.getText().toString())));
        pairCard.addView(pill("Unpair", () -> { LoungeClient.unpair(this); Status.event("lounge: unpaired"); render(); }));
        right.addView(pairCard, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(4), 0, 0));

        // ---- self-ADB pairing card ----
        LinearLayout adbCard = horizontal();
        adbCard.setGravity(Gravity.CENTER_VERTICAL);
        adbCard.setPadding(dp(16), dp(10), dp(10), dp(10));
        adbCard.setBackground(rounded(CARD, LINE, 1, 14));
        adbCode = new EditText(this);
        adbCode.setHint("Pairing code  (Developer options › Wireless debugging › Pair device)");
        adbCode.setInputType(InputType.TYPE_CLASS_NUMBER);
        adbCode.setTextColor(TEXT);
        adbCode.setHintTextColor(SUB);
        adbCode.setTextSize(14);
        adbCode.setBackground(focusable(0x00000000, 0xFF1D1B17, 10));
        adbCode.setPadding(dp(10), dp(8), dp(10), dp(8));
        adbCard.addView(adbCode, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        adbCard.addView(pill("Pair", () -> adbPair(adbCode.getText().toString())));
        right.addView(adbCard, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(8), 0, 0));
        // ---- end self-ADB ----

        // ---------- recent activity ----------
        root.addView(section("RECENT ACTIVITY"));
        events = text("", 14, SUB, Typeface.MONOSPACE);
        events.setLineSpacing(dp(3), 1f);
        events.setPadding(dp(18), dp(14), dp(18), dp(14));
        events.setBackground(rounded(0xFF111114, LINE, 1, 14));
        root.addView(events, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, 0));

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setBackgroundColor(BG);
        sv.addView(root);
        setContentView(sv);

        sRedirect.row.requestFocus();
        handlePairExtra(getIntent());
        openedAtBoot = getIntent() != null && getIntent().getBooleanExtra("boot", false);
        if (openedAtBoot) h.postDelayed(closeWhenApproved, 3000);
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        handlePairExtra(i);
        // Brought back by LogAccessGuard while already open: also close once a log source is back.
        if (i != null && i.getBooleanExtra("boot", false) && !openedAtBoot) {
            openedAtBoot = true;
            h.postDelayed(closeWhenApproved, 3000);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        MediaListener.smartTube(this);   // refreshes Status.mediaAccess for the "When video ends" hint
        LogAccessGuard.screenInFront = true;
        Updater.onScreenResumed(this);
        Updater.maybeCheck(this);
        h.post(refresh);
        // No log source yet: restart the in-app reader while this screen is in front, so Android
        // shows its "allow access to device logs" prompt (it is refused silently in the background).
        // Throttled: closing the prompt resumes this screen, which must not request a new prompt.
        long now = System.currentTimeMillis();
        if (!Status.logRouteAvailable() && now - lastConsentRequest > 60_000) {
            lastConsentRequest = now;
            h.postDelayed(LogWatcher::restartForConsent, 800);
        }
    }

    @Override protected void onPause() { super.onPause(); LogAccessGuard.screenInFront = false; h.removeCallbacks(refresh); }

    private static long lastConsentRequest;

    /** Opened automatically after boot: close again once a log source is available. */
    private boolean openedAtBoot;
    private final Runnable closeWhenApproved = new Runnable() {
        @Override public void run() {
            if (Status.logRouteAvailable()) { Status.event("closing status screen (log source available)"); finish(); }
            else h.postDelayed(this, 1000);
        }
    };

    private void handlePairExtra(Intent i) {
        String c = i == null ? null : i.getStringExtra("pair");
        if (c != null) pair(c);
        String a = i == null ? null : i.getStringExtra("adbpair");   // self-ADB: "CODE" or "CODE PORT"
        if (a != null) adbPair(a);
    }

    /** Self-ADB: pair KikoHop with this TV's wireless debugging (one time). */
    private void adbPair(String input) {
        Status.event("self-ADB: pairing…");
        new Thread(() -> {
            try {
                SelfAdb.pair(this, input);
                h.post(() -> { adbCode.setText(""); render(); });
            } catch (Exception e) {
                Status.event("self-ADB: pairing failed: " + e.getMessage());
            }
        }).start();
    }

    private void pair(String c) {
        Status.event("lounge: pairing…");
        new Thread(() -> {
            try {
                String name = LoungeClient.pair(this, c);
                Status.event("lounge: paired with \"" + name + "\"");
                h.post(this::render);
            } catch (Exception e) {
                Status.event("lounge: pairing failed: " + e.getMessage());
            }
        }).start();
    }

    // ---------------- render ----------------

    private void render() {
        boolean on = Status.enabled(this);
        boolean logOk = Status.logRouteAvailable();

        // overall badge
        if (!Status.serviceRunning) setBadge("Service off", RED);
        else if (!on) setBadge("Paused", SUB);
        else if (logOk) {
            String m = Status.resumeMode(this);
            setBadge(Status.RESUME_WAIT.equals(m) ? "Active  ·  wait for resume" : "Active  ·  instant", GREEN);
        }
        else setBadge("Fallback  ·  allow log access", AMBER);

        cService.set(Status.serviceRunning ? GREEN : RED,
                Status.serviceRunning ? "Running" : "Not running — switch it on in Accessibility settings");

        if (Status.selfAdbAlive()) cDetect.set(GREEN, "Self-ADB active — instant hop, no prompt after reboots");
        else if (Status.logApproved) cDetect.set(GREEN, "Log reader active — instant hop, Shorts stay in YouTube");
        else if (Status.relayAlive()) cDetect.set(GREEN, "adb relay active (heartbeat " + Status.ago(Status.relayLastSeen) + ")");
        else cDetect.set(AMBER, LogAccessGuard.describe());
        renderSlowBanner(on, logOk);
        renderUpdate();

        if (Status.selfAdbAlive()) cSelfAdb.set(GREEN, "Connected — reads YouTube's log as the adb shell user");
        else if (SelfAdb.isPaired(this)) cSelfAdb.set(AMBER, Status.selfAdbState);
        else cSelfAdb.set(SUB, "Not paired — optional: enter the wireless debugging pairing code below");

        String ls = Status.loungeState;
        boolean paired = LoungeClient.isPaired(this);
        if (!paired) cLounge.set(SUB, "Not paired — optional, enter the TV code below");
        else if (ls.startsWith("standby")) cLounge.set(GREEN, "Standby — connects only for a moment when needed");
        else if (ls.startsWith("connected")) cLounge.set(AMBER, "Connected (fallback) — YouTube blocks Shorts meanwhile");
        else cLounge.set(RED, ls);

        boolean wifi = wirelessDebuggingOn();
        cWifi.set(wifi ? GREEN : SUB, wifi ? "On" : "Off");
        wifiAction.setText(wifi ? "On" : (canWriteSecureSettings() ? "Press to switch on" : "Opens Developer options"));
        renderPairGrab();

        // Hops card: persisted counters (Stats.java), then the last hop and the last end-of-video action.
        String hops = Stats.summary(this);
        if (Status.lastRedirectAt > 0) hops += "\nLast: " + Status.lastRedirect + "  ·  " + Status.ago(Status.lastRedirectAt);
        if (EndOfVideo.lastAt > 0) hops += "\nVideo end: " + EndOfVideo.lastAction + "  ·  " + Status.ago(EndOfVideo.lastAt);
        cLast.set(Stats.total(this) > 0 ? GOLD : SUB, hops);

        sRedirect.set(on);
        String rm = Status.resumeMode(this);
        sResume.setLabel(rm.toUpperCase(java.util.Locale.US), !Status.RESUME_OFF.equals(rm),
                Status.RESUME_WAIT.equals(rm) ? "Wait ~2 s for YouTube's saved position, then open there"
                : "Off: SmartTube uses its own saved position");
        String em = EndOfVideo.mode(this);
        boolean noMedia = Boolean.FALSE.equals(Status.mediaAccess);
        sEnd.setLabel(em.toUpperCase(java.util.Locale.US), !EndOfVideo.OFF.equals(em),
                EndOfVideo.RETURN.equals(em) ? (noMedia ? "Needs notification access (see README)" : "Go back to YouTube when SmartTube's video finishes")
                : EndOfVideo.AUTOPLAY.equals(em) ? "Stay in SmartTube; it plays its next video (SmartTube's own setting)"
                : "Off: KikoHop does nothing; SmartTube's own setting decides");
        // playlists / casting from phone (PlaylistQueue, CastSignals)
        boolean kp = PlaylistQueue.keepPlaylists(this);
        sKeepPl.setLabel(kp ? "ON" : "OFF", kp, !kp ? "Off: only the selected video goes to SmartTube"
                : noMedia ? "Needs notification access (see README)"
                : "Queue the rest of a playlist or mix in SmartTube");
        String cm = CastSignals.mode(this);
        sCast.setLabel(CastSignals.label(cm), !CastSignals.HOP.equals(cm),
                CastSignals.KEEP.equals(cm) ? "Videos cast from a phone stay in YouTube (cast keeps working)"
                : CastSignals.QUEUE.equals(cm) ? "Cast videos hop with the phone's queue (the cast session ends)"
                : "Cast videos hop like any other (the cast session ends)");
        sPrewarm.set(Prewarm.enabled(this));
        sCover.set(Status.coverEnabled(this));
        sAutoUpd.set(Status.autoUpdate(this));
        sUntilPlay.set(Status.coverUntilPlaying(this) && Status.coverEnabled(this));
        sMute.set(Status.muteEnabled(this));

        String ev = Status.recentEvents();
        String[] lines = ev.split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(lines.length, 7); i++) sb.append(lines[i]).append('\n');
        events.setText(sb.length() == 0 ? "Nothing yet" : sb.toString().trim());
    }

    // ---------------- slow mode (LogAccessGuard) ----------------

    private static final long CONSENT_BLOCK_MS = 60_000;   // Android refuses a new prompt for ~1 min

    private void renderSlowBanner(boolean on, boolean logOk) {
        int st = LogAccessGuard.state;
        boolean show = Status.serviceRunning && on && !logOk
                && st != LogAccessGuard.NO_PERMISSION && st != LogAccessGuard.PAUSED;
        slowBanner.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        boolean asked = System.currentTimeMillis() - LogWatcher.lastStartAt < CONSENT_BLOCK_MS;
        slowBanner.setText(asked
                ? "KikoHop is in slow mode — press Allow on the prompt (\"Allow one-time access\")"
                : "KikoHop is in slow mode — press here, then Allow on Android's prompt");
    }

    private void askForLogAccess() {
        long wait = CONSENT_BLOCK_MS - (System.currentTimeMillis() - LogWatcher.lastStartAt);
        if (wait > 0) {
            android.widget.Toast.makeText(this, "Android can ask again in " + (wait / 1000 + 1) + " s",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        Status.event("asking Android for log access");
        LogWatcher.restartForConsent();
        render();
    }

    // ---------------- updates (Updater) ----------------

    private void renderUpdate() {
        boolean avail = Updater.updateAvailable(this);
        String prog = Updater.progress;
        if (avail) {
            android.text.SpannableStringBuilder t = new android.text.SpannableStringBuilder(
                    "Update to " + Updater.latestVersion + " available — Install");
            String notes = Updater.latestNotes;
            if (notes != null && !notes.isEmpty()) {
                int start = t.length();
                t.append('\n').append(notes);
                t.setSpan(new android.text.style.RelativeSizeSpan(0.8f), start, t.length(), 0);
                t.setSpan(new android.text.style.ForegroundColorSpan(SUB), start, t.length(), 0);
            }
            updTitle.setText(t);
            updValue.setText(prog != null ? prog : "");
            updPill.setText("Update " + Updater.latestVersion);
            updPill.setVisibility(View.VISIBLE);
        } else {
            updTitle.setText("Check for updates");
            long at = Updater.lastCheckAt;
            String v = Updater.clean(Updater.installedVersion(this));
            updValue.setText(prog != null ? prog : at == 0 ? "v" + v
                    : "v" + v + "  ·  up to date  ·  " + agoLong(at));
            updPill.setVisibility(View.GONE);
        }
    }

    private static String agoLong(long t) {
        long m = (System.currentTimeMillis() - t) / 60_000;
        return m < 1 ? "just checked" : m < 60 ? "checked " + m + "m ago"
                : m < 48 * 60 ? "checked " + (m / 60) + "h ago" : "checked " + (m / 1440) + "d ago";
    }

    private void setBadge(String t, int color) {
        badge.setText(t);
        badge.setTextColor(color == SUB ? TEXT : BG);
        badge.setBackground(rounded(color == SUB ? 0xFF2A2824 : color, 0, 0, 40));
    }

    // ---------------- components ----------------

    /** Status card: coloured dot + title + detail line. */
    private final class StatusCard {
        final View dot;
        final TextView detail;

        StatusCard(LinearLayout parent, String title) {
            LinearLayout card = horizontal();
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(16), dp(12), dp(16), dp(12));
            card.setBackground(rounded(CARD, LINE, 1, 14));
            dot = new View(this.ctx());
            card.addView(dot, lp(dp(12), dp(12), 0, 0, dp(14), 0));
            LinearLayout col = vertical();
            col.addView(text(title, 15, TEXT, Typeface.create("sans-serif-medium", Typeface.NORMAL)));
            detail = text("", 13, SUB, Typeface.create("sans-serif", Typeface.NORMAL));
            col.addView(detail);
            card.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            parent.addView(card, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(10)));
        }

        MainActivity ctx() { return MainActivity.this; }

        void set(int color, String text) {
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(color);
            dot.setBackground(g);
            detail.setText(text);
        }
    }

    /** Focusable setting row with a gold ON / grey OFF switch pill. */
    private final class SwitchRow {
        final LinearLayout row;
        final TextView pill, descView;

        SwitchRow(LinearLayout parent, String title, String desc, Runnable toggle) {
            row = horizontal();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(16), dp(11), dp(14), dp(11));
            row.setFocusable(true);
            row.setClickable(true);
            row.setBackground(focusable(CARD, CARD_FOCUS, 14));
            LinearLayout col = vertical();
            col.addView(text(title, 15, TEXT, Typeface.create("sans-serif-medium", Typeface.NORMAL)));
            descView = text(desc, 12, SUB, Typeface.create("sans-serif", Typeface.NORMAL));
            col.addView(descView);
            row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            pill = text("", 13, BG, Typeface.create("sans-serif-medium", Typeface.NORMAL));
            pill.setGravity(Gravity.CENTER);
            pill.setPadding(dp(14), dp(5), dp(14), dp(5));
            pill.setMinWidth(dp(58));
            row.addView(pill);
            row.setOnClickListener(v -> { toggle.run(); render(); });
            parent.addView(row, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(8)));
        }

        void setLabel(String label, boolean active, String desc) {
            set(active);
            pill.setText(label);
            descView.setText(desc);
        }

        void set(boolean on) {
            pill.setText(on ? "ON" : "OFF");
            pill.setTextColor(on ? BG : SUB);
            pill.setBackground(on ? rounded(GOLD, 0, 0, 40) : rounded(0x00000000, 0xFF4A463E, 1, 40));
        }
    }

    /** Focusable action row; returns the right-hand value label. */
    private TextView actionRow(LinearLayout parent, String title, String value, Runnable action) {
        LinearLayout row = horizontal();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        row.setFocusable(true);
        row.setClickable(true);
        row.setBackground(focusable(CARD, CARD_FOCUS, 14));
        row.addView(text(title, 15, TEXT, Typeface.create("sans-serif-medium", Typeface.NORMAL)),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView val = text(value, 13, GOLD, Typeface.create("sans-serif", Typeface.NORMAL));
        row.addView(val);
        row.addView(text("  ›", 18, GOLD, Typeface.DEFAULT));
        row.setOnClickListener(v -> action.run());
        parent.addView(row, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(8)));
        return val;
    }

    private TextView pill(String label, Runnable action) {
        TextView t = text(label, 14, GOLD_LIGHT, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(18), dp(8), dp(18), dp(8));
        t.setFocusable(true);
        t.setClickable(true);
        t.setBackground(focusable(0xFF1F1C16, CARD_FOCUS, 40));
        t.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.setMargins(dp(8), 0, 0, 0);
        t.setLayoutParams(p);
        return t;
    }

    private TextView section(String label) {
        TextView t = text(label, 12, GOLD, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setLetterSpacing(0.25f);
        t.setPadding(dp(4), dp(14), 0, dp(10));
        return t;
    }

    private View goldRule() {
        View v = new View(this);
        v.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0x00D4AF37, GOLD, 0x00D4AF37}));
        return v;
    }

    // ---------------- drawables / helpers ----------------

    private GradientDrawable rounded(int fill, int stroke, int strokeDp, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) g.setStroke(dp(strokeDp), stroke);
        return g;
    }

    /** Normal: dark card + hairline. Focused: warm card + 2dp gold border (clearly visible from the sofa). */
    private Drawable focusable(int normal, int focused, int radiusDp) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, rounded(focused, GOLD, 2, radiusDp));
        s.addState(new int[]{android.R.attr.state_pressed}, rounded(focused, GOLD, 2, radiusDp));
        s.addState(new int[]{}, rounded(normal, LINE, 1, radiusDp));
        return s;
    }

    private TextView text(String t, int sp, int color, Typeface tf) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextSize(sp);
        v.setTextColor(color);
        v.setTypeface(tf);
        return v;
    }

    private LinearLayout vertical() { LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.VERTICAL); return l; }
    private LinearLayout horizontal() { LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.HORIZONTAL); return l; }

    private LinearLayout.LayoutParams lp(int w, int hgt, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, hgt);
        p.setMargins(l, t, r, b);
        return p;
    }

    // ---------------- wireless debugging ----------------

    private static final String ADB_WIFI = "adb_wifi_enabled";   // Settings.Global key (Android 11+)

    private boolean wirelessDebuggingOn() {
        return Settings.Global.getInt(getContentResolver(), ADB_WIFI, 0) == 1;
    }

    private boolean canWriteSecureSettings() {
        return checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS")
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Switches wireless debugging on directly when WRITE_SECURE_SETTINGS was granted over adb
     * (adb shell pm grant local.yt2st android.permission.WRITE_SECURE_SETTINGS);
     * otherwise opens Developer options, where "Wireless debugging" is listed.
     */
    private void wirelessDebugging() {
        if (canWriteSecureSettings()) {
            try {
                Settings.Global.putInt(getContentResolver(), ADB_WIFI, 1);
                Status.event("wireless debugging switched on");
                android.widget.Toast.makeText(this, "Wireless debugging: on", android.widget.Toast.LENGTH_SHORT).show();
                render();
                return;
            } catch (SecurityException e) {
                Status.event("could not switch wireless debugging: " + e.getMessage());
            }
        }
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    // ---------------- pairing-code grab (PairingCodeGrabber) ----------------

    /** Line under the "Wireless debugging" row; holds the code only until pairing finishes. */
    private static volatile String grabLine;
    private static volatile long grabLineAt;
    private static final long GRAB_LINE_MS = PairingCodeGrabber.ARM_MS;

    private void renderPairGrab() {
        String l = grabLine;
        if (l != null && System.currentTimeMillis() - grabLineAt > GRAB_LINE_MS && !l.startsWith("Paired")) {
            grabLine = l = null;    // a code is only valid while Settings' pairing screen stays open
        }
        pairGrabView.setVisibility(l == null ? View.GONE : View.VISIBLE);
        pairGrabView.setText(l == null ? "" : l);
    }

    private static void setGrabLine(String l) { grabLine = l; grabLineAt = System.currentTimeMillis(); }

    /**
     * Long-press on "Wireless debugging": switch it on (when allowed), arm the grab, open Developer
     * options; KikoHop's accessibility service then clicks "Wireless debugging" > "Pair device with
     * pairing code" and reads the code. TvSettings has no exported intent for the Wireless
     * debugging screen itself (AOSP 14), so Developer options is the closest entry point.
     */
    private void pairingCodeGrab() {
        if (!wirelessDebuggingOn() && canWriteSecureSettings()) {
            try {
                Settings.Global.putInt(getContentResolver(), ADB_WIFI, 1);
                Status.event("wireless debugging switched on");
            } catch (SecurityException e) {
                Status.event("could not switch wireless debugging: " + e.getMessage());
            }
        }
        boolean armed = PairingCodeGrabber.arm(this, true, new GrabListener(getApplicationContext()));
        if (armed) {
            setGrabLine("Opening Wireless debugging › Pair device with pairing code…");
        } else {
            setGrabLine("Turn on KikoHop's accessibility service to read the pairing code automatically");
            android.widget.Toast.makeText(this, "KikoHop's accessibility service is off: open the pairing screen and type the code",
                    android.widget.Toast.LENGTH_LONG).show();
        }
        render();
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        } catch (Exception e) {
            PairingCodeGrabber.disarm("Developer options not available");
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    /** Gets the grabbed code while Settings' pairing screen is still in front, then pairs. */
    private static final class GrabListener implements PairingCodeGrabber.Listener {
        private final android.content.Context app;

        GrabListener(android.content.Context app) { this.app = app; }

        @Override public void onPairingInfo(String code, String host, int port) {
            String where = (host != null ? host : "this TV") + (port > 0 ? ":" + port : " (port: mDNS)");
            setGrabLine("Pairing code " + code + "  ·  " + where + "  —  pairing…");
            android.widget.Toast.makeText(app, "KikoHop read the pairing code — pairing…", android.widget.Toast.LENGTH_SHORT).show();
            // Pair right away, off the main thread: TvSettings stops the pairing server as soon as
            // its pairing screen is left, so KikoHop must not come to the front before this ends.
            new Thread(() -> {
                String result;
                boolean bringToFront = true;
                try {
                    result = SelfAdb.pair(app, code, host, port);
                    if (result == null) {
                        // No self-ADB client in this build: leave the code on screen for manual use.
                        setGrabLine("Pairing code " + code + "  ·  " + where + "  (self-ADB pairing not in this build)");
                        bringToFront = false;
                    } else {
                        Status.event("self-ADB: paired with " + result);
                        setGrabLine("Paired ✓  (" + where + ")");
                    }
                } catch (Throwable t) {
                    Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
                    Status.event("self-ADB: pairing failed: " + c.getMessage());
                    setGrabLine("Pairing failed: " + c.getMessage());
                }
                if (bringToFront) {
                    android.content.Context ctx = RedirectService.instance != null ? RedirectService.instance : app;
                    try {
                        ctx.startActivity(new Intent(ctx, MainActivity.class)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                    } catch (Exception ignored) {}
                }
            }, "pairgrab").start();
        }

        @Override public void onGrabStatus(String status) {
            String l = grabLine;
            if (l != null && (l.startsWith("Paired") || l.startsWith("Pairing"))) return;
            setGrabLine("Pairing code not read: " + status);
        }
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }
}
