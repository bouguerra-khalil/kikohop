package local.yt2st;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Setup wizard, no computer needed: accessibility service, Developer options, Wireless debugging,
 * pair KikoHop's own adb client (PairGrabFlow), then KikoHop grants its permissions itself
 * (SelfGrant). Each step shows a live green/amber state and one action button.
 * Opened automatically on first launch while setup is incomplete (see {@link #shouldAutoShow}),
 * and from "Setup" on the control screen.
 */
public class SetupActivity extends Activity {
    private static final String PREF_DONE = "setupDone", PREF_AUTO_SHOWN = "setupAutoShown";

    /** Read by SelfGrant: reopen the wizard after the restart that granting READ_LOGS causes. */
    static volatile boolean inFront;

    private final Ui ui = new Ui(this);
    private final Handler h = new Handler(Looper.getMainLooper());
    private Step sA11y, sDev, sWifi, sPair, sGrant, sSmartTube, sRemote;
    private TextView progress, banner, finishBtn;
    private final TextView[] grantLines = new TextView[SelfGrant.COUNT];
    private EditText tvCode;
    private boolean grantsTriedThisResume, finishing, a11yBusy;

    private final Runnable refresh = new Runnable() {
        @Override public void run() { render(); h.postDelayed(this, 700); }
    };

    // ---------------- auto-show (called by MainActivity) ----------------

    static boolean complete(Context c) {
        return Status.serviceRunning && SelfAdb.isPaired(c) && SelfGrant.allGranted(c);
    }

    /**
     * True on the first launch while setup is incomplete, and afterwards while the accessibility
     * service is off, until the wizard was finished once. Marks the wizard as shown.
     */
    static boolean shouldAutoShow(Context c) {
        android.content.SharedPreferences p = Status.prefs(c);
        if (p.getBoolean(PREF_DONE, false) || complete(c)) return false;
        if (p.getBoolean(PREF_AUTO_SHOWN, false) && Status.serviceRunning) return false;
        p.edit().putBoolean(PREF_AUTO_SHOWN, true).apply();
        return true;
    }

    // ---------------- layout ----------------

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().getDecorView().setBackgroundColor(Ui.BG);

        LinearLayout root = ui.vertical();
        root.setPadding(dp(40), dp(28), dp(40), dp(28));
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xFF141210, Ui.BG, Ui.BG}));

        LinearLayout header = ui.header("Set up KikoHop", "A few steps with the remote  ·  no computer needed");
        progress = ui.text("", 15, Ui.BG, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        progress.setPadding(dp(18), dp(8), dp(18), dp(8));
        header.addView(progress);
        root.addView(header);
        root.addView(ui.goldRule(), ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(1), 0, dp(18), 0, dp(14)));

        banner = ui.text("", 20, Ui.BG, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        banner.setGravity(Gravity.CENTER);
        banner.setPadding(dp(20), dp(16), dp(20), dp(16));
        banner.setBackground(ui.rounded(Ui.GREEN, 0, 0, 14));
        banner.setVisibility(View.GONE);
        root.addView(banner, ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(12)));

        sA11y = new Step(root, 1, "Turn on KikoHop's accessibility service",
                "Select KikoHop redirect and switch it on. KikoHop then knows which app is on screen.",
                "Open settings", this::accessibilityAction);
        sDev = new Step(root, 2, "Turn on Developer options",
                "Go to System › About, select Android TV OS build and press OK 7 times, then come back.",
                "Open About", () -> open(Settings.ACTION_DEVICE_INFO_SETTINGS));
        sWifi = new Step(root, 3, "Turn on Wireless debugging",
                "In Developer options, switch on Wireless debugging. If asked, choose Always allow on this network.",
                "Open Developer options", this::wirelessAction);
        sPair = new Step(root, 4, "Pair KikoHop with Wireless debugging",
                "Press Pair. KikoHop opens the pairing screen and reads the code itself. "
                        + "Don't press anything until KikoHop comes back (about 10 seconds).",
                "Pair", this::pairAction);
        sGrant = new Step(root, 5, "Permissions",
                "Once paired, KikoHop gives itself these permissions:", "Grant now",
                () -> { SelfGrant.startAsync(this, true); render(); });
        for (int i = 0; i < SelfGrant.COUNT; i++) {
            grantLines[i] = ui.text("", 13, Ui.SUB, Typeface.create("sans-serif", Typeface.NORMAL));
            sGrant.extra.addView(grantLines[i]);
        }
        sSmartTube = new Step(root, 6, "Install SmartTube",
                "KikoHop plays videos in SmartTube. Press Install: KikoHop downloads SmartTube's latest "
                        + "release from its GitHub page; confirm Android's install prompt.",
                "Install", () -> SmartTubeInstaller.install(this));
        sRemote = new Step(root, 7, "Link the YouTube remote (optional)",
                "In YouTube, open Settings › Link with TV code. Type the code here, then press Link.",
                "Link", this::linkRemote);
        tvCode = new EditText(this);
        tvCode.setHint("TV code");
        tvCode.setInputType(InputType.TYPE_CLASS_NUMBER);
        tvCode.setTextColor(Ui.TEXT);
        tvCode.setHintTextColor(Ui.SUB);
        tvCode.setTextSize(14);
        tvCode.setBackground(ui.focusable(0x00000000, 0xFF1D1B17, 10));
        tvCode.setPadding(dp(10), dp(6), dp(10), dp(6));
        sRemote.extra.addView(tvCode, ui.lp(dp(320), ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(4), 0, 0));

        LinearLayout footer = ui.horizontal();
        footer.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        TextView later = ui.pill("Later", this::goMain);
        footer.addView(later);
        finishBtn = ui.pill("Finish", this::finishSetup);
        finishBtn.setTextColor(Ui.BG);
        finishBtn.setBackground(ui.focusable(Ui.GOLD, 0xFFF3D36B, 40));
        footer.addView(finishBtn);
        root.addView(footer, ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, dp(8), 0, 0));

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setBackgroundColor(Ui.BG);
        sv.addView(root);
        setContentView(sv);
        render();
        focusFirstOpenStep();
    }

    @Override protected void onResume() {
        super.onResume();
        grantsTriedThisResume = false;
        inFront = true;
        SelfGrant.afterRestart(this, false);   // log a READ_LOGS grant that restarted KikoHop
        MediaListener.smartTube(this);
        SmartTubeInstaller.onScreenResumed(this);   // installs SmartTube when it is missing
        h.post(refresh);
    }

    @Override protected void onPause() { super.onPause(); inFront = false; h.removeCallbacks(refresh); }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);   // brought back after pairing (PairGrabFlow)
        render();
        focusFirstOpenStep();
    }

    // ---------------- state ----------------

    private boolean a11yOn() { return Status.serviceRunning; }
    private boolean devOn() { return Settings.Global.getInt(getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1; }
    private boolean wifiOn() { return Settings.Global.getInt(getContentResolver(), "adb_wifi_enabled", 0) == 1; }
    private boolean canWss() { return checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == android.content.pm.PackageManager.PERMISSION_GRANTED; }

    private void render() {
        if (finishing) return;
        boolean a11y = a11yOn(), dev = devOn(), wifi = wifiOn(), paired = SelfAdb.isPaired(this);
        boolean grants = SelfGrant.allGranted(this), remote = LoungeClient.isPaired(this);

        // 1. accessibility
        if (a11y) sA11y.set(Ui.GREEN, "On", null);
        else if (a11yBusy) sA11y.set(Ui.AMBER, "Switching on…", null);
        else if (SelfGrant.accessibilityListed(this)) sA11y.set(Ui.AMBER, "Switched on — starting…", null);
        else if (SelfGrant.canEnableAccessibility(this)) sA11y.set(Ui.AMBER, "Off — KikoHop can switch it on for you", "Turn on");
        else sA11y.set(Ui.AMBER, "Off — if the switch is greyed out, see \"Restricted setting\" in the README", "Open settings");

        // 2. developer options
        sDev.set(dev ? Ui.GREEN : Ui.AMBER, dev ? "On" : "Off", null);

        // 3. wireless debugging
        if (wifi) sWifi.set(Ui.GREEN, "On", null);
        else if (canWss()) sWifi.set(Ui.AMBER, "Off — KikoHop can switch it on", "Turn on");
        else sWifi.set(dev ? Ui.AMBER : Ui.SUB, dev ? "Off" : "Off — do step 2 first", "Open Developer options");

        // 4. pairing
        String line = PairGrabFlow.line();
        if (paired && Status.selfAdbAlive()) sPair.set(Ui.GREEN, "Paired · connected", "Pair again");
        else if (paired) sPair.set(Ui.GREEN, "Paired · " + Status.selfAdbState, "Pair again");
        else if (line != null) sPair.set(Ui.AMBER, line, null);
        else if (!a11y) sPair.set(Ui.SUB, "Do step 1 first (KikoHop reads the code through it)", null);
        else if (!wifi && !canWss()) sPair.set(Ui.SUB, "Do step 3 first", null);
        else sPair.set(Ui.AMBER, "Not paired", null);

        // 5. permissions (auto-run once per visit when paired)
        for (int i = 0; i < SelfGrant.COUNT; i++) {
            boolean g = SelfGrant.granted(this, i);
            grantLines[i].setText((g ? "✓  " : "•  ") + SelfGrant.LABELS[i]);
            grantLines[i].setTextColor(g ? Ui.GREEN : Ui.SUB);
        }
        String res = SelfGrant.lastResult;
        if (grants) sGrant.set(Ui.GREEN, "All granted", null);
        else if (!paired) sGrant.set(Ui.SUB, "Waiting for step 4", null);
        else if (SelfGrant.isRunning()) sGrant.set(Ui.AMBER, res.isEmpty() ? "Granting…" : res, null);
        else sGrant.set(Ui.AMBER, res.isEmpty() ? "Missing" : res, null);
        if (paired && !grants && !grantsTriedThisResume && !SelfGrant.isRunning()) {
            grantsTriedThisResume = true;
            SelfGrant.startAsync(this, false);
        }

        // 6. SmartTube
        boolean st = !SmartTubeInstaller.missing(this);
        String stProg = SmartTubeInstaller.progress;
        if (st) sSmartTube.set(Ui.GREEN, "Installed", "Installed");
        else if (SmartTubeInstaller.busy()) sSmartTube.set(Ui.AMBER, stProg != null ? stProg : "Installing…", "Installing…");
        else sSmartTube.set(Ui.AMBER, stProg != null ? stProg : "Not installed", null);

        // 7. YouTube remote
        sRemote.set(remote ? Ui.GREEN : Ui.SUB, remote ? "Linked" : "Not linked (optional)", null);

        int done = (a11y ? 1 : 0) + (dev ? 1 : 0) + (wifi ? 1 : 0) + (paired ? 1 : 0) + (grants ? 1 : 0) + (st ? 1 : 0);
        boolean all = done == 6;
        progress.setText(all ? "Ready" : done + " of 6 done");
        progress.setTextColor(all ? Ui.BG : Ui.TEXT);
        progress.setBackground(ui.rounded(all ? Ui.GREEN : 0xFF2A2824, 0, 0, 40));
        finishBtn.setText(all ? "Finish" : "Finish anyway");
    }

    private void focusFirstOpenStep() {
        Step[] steps = {sA11y, sDev, sWifi, sPair, sGrant, sSmartTube};
        boolean[] ok = {a11yOn(), devOn(), wifiOn(), SelfAdb.isPaired(this), SelfGrant.allGranted(this),
                !SmartTubeInstaller.missing(this)};
        for (int i = 0; i < steps.length; i++) {
            if (!ok[i]) { steps[i].button.requestFocus(); return; }
        }
        finishBtn.requestFocus();
    }

    // ---------------- actions ----------------

    private void open(String action) {
        try {
            startActivity(new Intent(action));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    private void accessibilityAction() {
        if (a11yOn()) { open(Settings.ACTION_ACCESSIBILITY_SETTINGS); return; }
        if (!SelfGrant.canEnableAccessibility(this)) { open(Settings.ACTION_ACCESSIBILITY_SETTINGS); return; }
        a11yBusy = true;
        render();
        new Thread(() -> {
            String err = SelfGrant.enableAccessibility(getApplicationContext());
            h.post(() -> {
                a11yBusy = false;
                if (err != null) {
                    Toast.makeText(this, "Could not switch it on (" + err + ") — opening settings", Toast.LENGTH_LONG).show();
                    open(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                }
                render();
            });
        }, "setup-a11y").start();
    }

    private void wirelessAction() {
        if (!wifiOn() && canWss()) {
            new Thread(() -> {
                String why = SelfAdb.ensureWirelessDebugging(getApplicationContext());
                h.post(() -> {
                    if (why != null) {
                        Toast.makeText(this, why, Toast.LENGTH_LONG).show();
                        open(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
                    }
                    render();
                });
            }, "setup-wifi").start();
            return;
        }
        open(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
    }

    private void pairAction() {
        if (!a11yOn()) { toast("Do step 1 first: KikoHop reads the pairing code through its accessibility service"); return; }
        if (!wifiOn() && !canWss()) { toast("Do step 3 first: switch on Wireless debugging"); return; }
        if (PairGrabFlow.busy()) { toast("Pairing is already running"); return; }
        PairGrabFlow.start(this, SetupActivity.class);   // same path as the long-press on "Wireless debugging"
        render();
    }

    private void linkRemote() {
        String code = tvCode.getText().toString();
        Status.event("lounge: pairing…");
        new Thread(() -> {
            try {
                String name = LoungeClient.pair(this, code);
                Status.event("lounge: paired with \"" + name + "\"");
                h.post(() -> { tvCode.setText(""); render(); });
            } catch (Exception e) {
                Status.event("lounge: pairing failed: " + e.getMessage());
                h.post(() -> toast("Linking failed: " + e.getMessage()));
            }
        }, "setup-lounge").start();
    }

    private void finishSetup() {
        Status.prefs(this).edit().putBoolean(PREF_DONE, true).apply();
        boolean all = complete(this);
        finishing = true;
        banner.setText(all ? "You're set ✓   KikoHop is ready." : "Saved. Come back any time with Setup on the KikoHop screen.");
        banner.setBackground(ui.rounded(all ? Ui.GREEN : Ui.AMBER, 0, 0, 14));
        banner.setVisibility(View.VISIBLE);
        ((ScrollView) banner.getParent().getParent()).smoothScrollTo(0, 0);
        h.postDelayed(this::goMain, 1800);
    }

    private void goMain() {
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    private int dp(int v) { return ui.dp(v); }

    // ---------------- step row ----------------

    /** Numbered step: coloured number badge, title, instructions, live state, one action button. */
    private final class Step {
        final TextView num, state, button;
        final LinearLayout extra;
        private final String defaultLabel, number;

        Step(LinearLayout parent, int n, String title, String how, String buttonLabel, Runnable action) {
            defaultLabel = buttonLabel;
            number = String.valueOf(n);
            LinearLayout card = ui.horizontal();
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(16), dp(12), dp(14), dp(12));
            card.setBackground(ui.rounded(Ui.CARD, Ui.LINE, 1, 14));

            num = ui.text(String.valueOf(n), 15, Ui.BG, Typeface.create("sans-serif-medium", Typeface.NORMAL));
            num.setGravity(Gravity.CENTER);
            card.addView(num, ui.lp(dp(30), dp(30), 0, 0, dp(16), 0));

            LinearLayout col = ui.vertical();
            col.addView(ui.text(title, 16, Ui.TEXT, Typeface.create("sans-serif-medium", Typeface.NORMAL)));
            TextView howView = ui.text(how, 13, Ui.SUB, Typeface.create("sans-serif", Typeface.NORMAL));
            howView.setPadding(0, dp(2), 0, 0);
            col.addView(howView);
            extra = ui.vertical();
            col.addView(extra);
            state = ui.text("", 13, Ui.AMBER, Typeface.create("sans-serif-medium", Typeface.NORMAL));
            state.setPadding(0, dp(4), 0, 0);
            col.addView(state);
            card.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

            button = ui.pill(buttonLabel, () -> { action.run(); render(); });
            button.setMinWidth(dp(150));
            card.addView(button);
            parent.addView(card, ui.lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(10)));
        }

        /** label null = the default button label. */
        void set(int color, String stateText, String label) {
            num.setBackground(ui.dot(color == Ui.SUB ? 0xFF4A463E : color));
            num.setText(color == Ui.GREEN ? "✓" : number);
            state.setText(stateText);
            state.setTextColor(color == Ui.SUB ? Ui.SUB : color);
            button.setText(label != null ? label : defaultLabel);
        }
    }
}
