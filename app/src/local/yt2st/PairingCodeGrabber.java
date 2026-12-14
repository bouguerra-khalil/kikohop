package local.yt2st;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.content.res.Resources;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the wireless-debugging pairing code (and the pairing IP:port) from the TV's Settings
 * screen "Pair device with pairing code", so KikoHop can pair its own adb client without typing.
 *
 * Scope (privacy): it does nothing unless {@link #arm} was called (long-press on "Wireless
 * debugging" in KikoHop), stays armed for at most {@link #ARM_MS}, and only ever reads windows whose
 * package is a Settings app. While disarmed, KikoHop's accessibility service receives only
 * window-state events (which app is in front), exactly as before. The code is handed to the
 * listener once and never logged or stored here.
 *
 * Android TV Settings (AOSP 14, packages/apps/TvSettings, com.android.tv.settings):
 *   Developer options (DevelopmentFragment, pref key "toggle_adb_wireless", title
 *   "Wireless debugging") -> WirelessDebuggingFragment (pref key "adb_pair_method_code_pref",
 *   title "Pair device with pairing code") -> WirelessDebuggingFragment$PairingCodeFragment, a
 *   Leanback GuidedStep whose action row (layout pairing_code_guided_action) holds the TextViews
 *   id/pairing_code (6 digits) and id/ip_address_port ("192.168.x.y:port"). The code arrives a
 *   moment after the screen opens (broadcast from adbd), and pairing is only possible while that
 *   screen stays in front (its onPause() calls disablePairing()). No exported intent opens
 *   WirelessDebuggingFragment directly, so KikoHop opens Developer options and clicks through.
 * Phone Settings (AdbWirelessDialog, layout adb_wireless_dialog) uses id/pairing_code and id/ip_addr.
 */
final class PairingCodeGrabber {

    /** Receives the grabbed pairing info on the main thread. */
    interface Listener {
        /** host may be null when it could not be read; port is 0 when unknown (find it over mDNS). */
        void onPairingInfo(String code, String host, int port);

        /** Progress / end of a grab without a code (timeout, cancelled, ...). Never contains the code. */
        default void onGrabStatus(String status) {}
    }

    /** How long a grab stays armed after the long-press. */
    static final long ARM_MS = 120_000;
    /** Automatic clicking through Settings stops after this; afterwards KikoHop only watches. */
    private static final long AUTO_MS = 30_000;
    private static final long TICK_MS = 700;
    private static final long CLICK_GAP_MS = 1500;
    private static final int MAX_CLICKS = 3, MAX_SCROLLS = 25;

    static final String TV_SETTINGS = "com.android.tv.settings";
    static final String PHONE_SETTINGS = "com.android.settings";

    // Resource names in the Settings apps (TvSettings layout pairing_code_guided_action / phone adb_wireless_dialog).
    private static final String[] CODE_IDS = {"pairing_code"};
    private static final String[] ADDR_IDS = {"ip_address_port", "ip_addr"};

    private static final Pattern CODE = Pattern.compile("^\\s*(\\d{6})\\s*$");
    private static final Pattern HOST_PORT = Pattern.compile(
            "^\\s*(\\d{1,3}(?:\\.\\d{1,3}){3}|\\[[0-9A-Fa-f:.%a-z0-9]+\\]|null)?:(\\d{2,5})\\s*$");

    // English and French fallbacks when the Settings app's own strings cannot be resolved.
    private static final String[] WD_FALLBACK = {"Wireless debugging", "Débogage sans fil"};
    private static final String[] PAIR_FALLBACK = {"Pair device with pairing code",
            "Associer l'appareil avec un code d'association", "Associer l’appareil avec un code d’association"};

    private static final Handler main = new Handler(Looper.getMainLooper());

    // ---- state (main thread only) ----
    private static boolean armed;
    private static boolean auto;
    private static long armedAt;
    private static Listener listener;
    private static AccessibilityService service;
    private static int savedEventTypes, savedFlags;
    private static final Set<String> settingsPkgs = new HashSet<>();
    private static final List<String> wdLabels = new ArrayList<>(), pairLabels = new ArrayList<>();
    private static int wdClicks, pairClicks, scrolls;
    private static long lastActionAt;
    private static boolean sawPairingScreen;
    private static long codeSeenAt;
    private static final long ADDR_WAIT_MS = 3000;

    private PairingCodeGrabber() {}

    static boolean isArmed() { return armed; }

    /**
     * Arms a grab. {@code autoNavigate}: also click "Wireless debugging" and "Pair device with
     * pairing code" in Settings (the caller opens Developer options). Returns false when KikoHop's
     * accessibility service is not running (then nothing can be read).
     */
    static boolean arm(Context c, boolean autoNavigate, Listener l) {
        AccessibilityService s = RedirectService.instance;
        if (s == null) return false;
        if (armed) disarm(null);
        service = s;
        listener = l;
        auto = autoNavigate;
        armedAt = System.currentTimeMillis();
        wdClicks = pairClicks = scrolls = 0;
        lastActionAt = 0;
        sawPairingScreen = false;
        codeSeenAt = 0;
        resolveSettings(c);
        widenServiceInfo(s);
        armed = true;
        main.removeCallbacks(tick);
        main.postDelayed(tick, TICK_MS);
        main.removeCallbacks(timeout);
        main.postDelayed(timeout, ARM_MS);
        Status.event("pairing-code grab armed (" + (ARM_MS / 1000) + " s, Settings only)");
        return true;
    }

    /** Stops watching; restores the service to window-state events only. */
    static void disarm(String why) {
        if (!armed) return;
        armed = false;
        main.removeCallbacks(tick);
        main.removeCallbacks(eventScan);
        main.removeCallbacks(timeout);
        restoreServiceInfo();
        Listener l = listener;
        listener = null;
        service = null;
        if (why != null) {
            Status.event("pairing-code grab: " + why);
            if (l != null) l.onGrabStatus(why);
        }
    }

    /** Settings package that opens Developer options on this device (TvSettings on Android TV). */
    static String developerOptionsPackage(Context c) {
        try {
            ResolveInfo ri = c.getPackageManager().resolveActivity(
                    new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS), 0);
            if (ri != null && ri.activityInfo != null) return ri.activityInfo.packageName;
        } catch (Exception ignored) {}
        return null;
    }

    // ---------------- events (forwarded by RedirectService) ----------------

    /** Called for every accessibility event; cheap no-op unless armed and the event is from Settings. */
    static void onEvent(AccessibilityEvent e) {
        if (!armed || e == null || e.getPackageName() == null) return;
        if (!settingsPkgs.contains(e.getPackageName().toString())) return;
        int t = e.getEventType();
        if (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || t == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                || t == AccessibilityEvent.TYPE_WINDOWS_CHANGED || t == AccessibilityEvent.TYPE_VIEW_FOCUSED) {
            // Coalesce bursts of content changes into one scan (the periodic tick keeps running too).
            main.removeCallbacks(eventScan);
            main.postDelayed(eventScan, 150);
        }
    }

    private static final Runnable timeout = () -> disarm(sawPairingScreen
            ? "timed out (pairing screen seen, code not readable)" : "timed out (pairing screen not opened)");

    private static final Runnable tick = new Runnable() {
        @Override public void run() {
            safeScan();
            if (armed) { main.removeCallbacks(this); main.postDelayed(this, TICK_MS); }
        }
    };

    private static final Runnable eventScan = PairingCodeGrabber::safeScan;

    private static void safeScan() {
        if (!armed) return;
        try { scan(); } catch (Exception ex) { Status.event("pairing-code grab error: " + ex.getClass().getSimpleName()); }
    }

    // ---------------- scanning ----------------

    private static void scan() {
        for (AccessibilityNodeInfo root : settingsRoots()) {
            if (tryRead(root)) return;
        }
        if (!auto || System.currentTimeMillis() - armedAt > AUTO_MS || sawPairingScreen) return;
        if (System.currentTimeMillis() - lastActionAt < CLICK_GAP_MS) return;
        for (AccessibilityNodeInfo root : settingsRoots()) {
            if (navigate(root)) return;
        }
    }

    /** Roots of the Settings windows on screen (never any other app). */
    private static List<AccessibilityNodeInfo> settingsRoots() {
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        AccessibilityService s = service;
        if (s == null) return out;
        try {
            for (AccessibilityWindowInfo w : s.getWindows()) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && r.getPackageName() != null && settingsPkgs.contains(r.getPackageName().toString())) out.add(r);
            }
        } catch (Exception ignored) {}
        if (out.isEmpty()) {
            AccessibilityNodeInfo r = s.getRootInActiveWindow();
            if (r != null && r.getPackageName() != null && settingsPkgs.contains(r.getPackageName().toString())) out.add(r);
        }
        return out;
    }

    /** Looks for the pairing code; on success hands it over and disarms. True = stop scanning this tick. */
    private static boolean tryRead(AccessibilityNodeInfo root) {
        String pkg = root.getPackageName().toString();
        String code = null, addr = null;
        boolean byId = false;
        // 1) By resource id (needs FLAG_REPORT_VIEW_IDS, set while armed).
        for (String id : CODE_IDS) {
            for (AccessibilityNodeInfo n : byId(root, pkg, id)) {
                sawPairingScreen = true;
                Matcher m = CODE.matcher(text(n));
                if (m.matches()) { code = m.group(1); byId = true; break; }
            }
            if (code != null) break;
        }
        if (code != null) {
            for (String id : ADDR_IDS) {
                for (AccessibilityNodeInfo n : byId(root, pkg, id)) {
                    if (HOST_PORT.matcher(text(n)).matches()) { addr = text(n); break; }
                }
                if (addr != null) break;
            }
        }
        // 2) Fallback (labels are localized, so no text labels): the first 6-digit text node
        //    followed, in tree order, by a host:port text node (the pairing address follows the
        //    code in both layouts). Both are required, so a stray 6-digit number elsewhere in
        //    Settings is not taken. A host:port before the code may be Wireless debugging's own
        //    connect port, so it is never used.
        if (code == null) {
            String[] found = scanText(root);
            if (found[0] != null && found[1] != null) { code = found[0]; addr = found[1]; }
        }
        if (code == null) return false;
        // The address arrives in a second broadcast just after the code: wait briefly for it.
        long now = System.currentTimeMillis();
        if (codeSeenAt == 0) codeSeenAt = now;
        if (addr == null && now - codeSeenAt < ADDR_WAIT_MS) return true;
        String host = null;
        int port = 0;
        if (addr != null) {
            Matcher m = HOST_PORT.matcher(addr);
            if (m.matches()) {
                host = m.group(1) == null || "null".equals(m.group(1)) ? null : m.group(1).replace("[", "").replace("]", "");
                try { port = Integer.parseInt(m.group(2)); } catch (NumberFormatException ignored) {}
                if (port < 1 || port > 65535) port = 0;
            }
        }
        Listener l = listener;
        Status.event("pairing code read from Settings (" + (byId ? "by id" : "by text") + ", port "
                + (port > 0 ? String.valueOf(port) : "unknown") + ")");
        disarm(null);
        if (l != null) l.onPairingInfo(code, host, port);
        return true;
    }

    /** Pre-order walk: returns {code, address-after-code}. */
    private static String[] scanText(AccessibilityNodeInfo root) {
        String code = null, addr = null;
        ArrayDeque<AccessibilityNodeInfo> stack = new ArrayDeque<>();
        stack.push(root);
        int visited = 0;
        while (!stack.isEmpty() && visited++ < 2000) {
            AccessibilityNodeInfo n = stack.pop();
            String t = text(n);
            if (!t.isEmpty()) {
                if (code == null) {
                    Matcher m = CODE.matcher(t);
                    if (m.matches() && !n.isEditable()) code = m.group(1);
                } else if (HOST_PORT.matcher(t).matches()) {
                    addr = t;
                    break;
                }
            }
            for (int i = n.getChildCount() - 1; i >= 0; i--) {
                AccessibilityNodeInfo ch = n.getChild(i);
                if (ch != null) stack.push(ch);
            }
        }
        return new String[]{code, addr};
    }

    // ---------------- automatic navigation ----------------

    /** One step towards the pairing screen. Returns true when an action was performed. */
    private static boolean navigate(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo pair = findLabel(root, pairLabels);
        AccessibilityNodeInfo wd = findLabel(root, wdLabels);
        // Two-panel Settings may show "Pair device..." in a preview pane before Wireless debugging
        // is entered; if clicking it twice did nothing, enter Wireless debugging first.
        boolean preferWd = wd != null && pairClicks >= 2 && wdClicks == 0;
        if (pair != null && pairClicks < MAX_CLICKS && !preferWd) {
            if (click(pair)) { pairClicks++; Status.event("pairing-code grab: opening \"pair with code\""); return true; }
        }
        if (wd != null && wdClicks < MAX_CLICKS) {
            if (click(wd)) { wdClicks++; Status.event("pairing-code grab: opening Wireless debugging"); return true; }
        }
        if (pair == null && wd == null && scrolls < MAX_SCROLLS) {
            AccessibilityNodeInfo list = scrollable(root);
            if (list != null && list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                scrolls++;
                lastActionAt = System.currentTimeMillis();
                return true;
            }
        }
        return false;
    }

    /** A visible node whose whole text equals one of the labels (case-insensitive). */
    private static AccessibilityNodeInfo findLabel(AccessibilityNodeInfo root, List<String> labels) {
        for (String label : labels) {
            List<AccessibilityNodeInfo> hits;
            try { hits = root.findAccessibilityNodeInfosByText(label); } catch (Exception e) { continue; }
            if (hits == null) continue;
            for (AccessibilityNodeInfo n : hits) {
                if (n.isVisibleToUser() && norm(text(n)).equals(norm(label))) return n;
            }
        }
        return null;
    }

    /** Clicks the node or its nearest clickable ancestor (at most 3 levels up, never a list). */
    private static boolean click(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo target = n;
        for (int up = 0; target != null && up <= 3; up++) {
            if (target.isScrollable()) return false;
            if (target.isClickable() && target.isEnabled()) {
                if (target.isFocusable()) target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                boolean ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                if (ok) lastActionAt = System.currentTimeMillis();
                return ok;
            }
            target = target.getParent();
        }
        return false;
    }

    /** The list that holds the input focus, else the first scrollable node. */
    private static AccessibilityNodeInfo scrollable(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        for (AccessibilityNodeInfo p = f; p != null; p = p.getParent()) if (p.isScrollable()) return p;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        int visited = 0;
        while (!q.isEmpty() && visited++ < 500) {
            AccessibilityNodeInfo n = q.poll();
            if (n.isScrollable()) return n;
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo ch = n.getChild(i);
                if (ch != null) q.add(ch);
            }
        }
        return null;
    }

    // ---------------- service info (widened only while armed) ----------------

    private static void widenServiceInfo(AccessibilityService s) {
        try {
            AccessibilityServiceInfo info = s.getServiceInfo();
            if (info == null) return;
            savedEventTypes = info.eventTypes;
            savedFlags = info.flags;
            info.eventTypes |= AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED | AccessibilityEvent.TYPE_WINDOWS_CHANGED
                    | AccessibilityEvent.TYPE_VIEW_FOCUSED;
            info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                    | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            s.setServiceInfo(info);
        } catch (Exception e) {
            Status.event("pairing-code grab: could not widen service info: " + e.getMessage());
        }
    }

    private static void restoreServiceInfo() {
        AccessibilityService s = service;
        if (s == null) return;
        try {
            AccessibilityServiceInfo info = s.getServiceInfo();
            if (info == null) return;
            info.eventTypes = savedEventTypes != 0 ? savedEventTypes : AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
            info.flags = savedFlags;
            s.setServiceInfo(info);
        } catch (Exception ignored) {}
    }

    // ---------------- Settings package + localized labels ----------------

    private static void resolveSettings(Context c) {
        settingsPkgs.clear();
        settingsPkgs.add(TV_SETTINGS);
        settingsPkgs.add(PHONE_SETTINGS);
        String dev = developerOptionsPackage(c);
        if (dev != null) settingsPkgs.add(dev);
        wdLabels.clear();
        pairLabels.clear();
        // The Settings app's own (localized) strings; SettingsLib strings are merged into the app.
        for (String pkg : settingsPkgs) {
            addString(c, pkg, "enable_adb_wireless", wdLabels);
            addString(c, pkg, "adb_pair_method_code_title", pairLabels);
        }
        for (String s : WD_FALLBACK) if (!wdLabels.contains(s)) wdLabels.add(s);
        for (String s : PAIR_FALLBACK) if (!pairLabels.contains(s)) pairLabels.add(s);
    }

    private static void addString(Context c, String pkg, String name, List<String> out) {
        try {
            Resources r = c.getPackageManager().getResourcesForApplication(pkg);
            int id = r.getIdentifier(name, "string", pkg);
            if (id == 0) return;
            String s = r.getString(id);
            if (s != null && !s.isEmpty() && !out.contains(s)) out.add(s);
        } catch (Exception ignored) {}
    }

    // ---------------- helpers ----------------

    private static List<AccessibilityNodeInfo> byId(AccessibilityNodeInfo root, String pkg, String id) {
        try {
            List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByViewId(pkg + ":id/" + id);
            return l != null ? l : new ArrayList<>();
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private static String text(AccessibilityNodeInfo n) {
        CharSequence t = n == null ? null : n.getText();
        return t == null ? "" : t.toString();
    }

    /** Lower-case, straight apostrophes, ASCII hyphens and spaces: tolerant label comparison. */
    private static String norm(String s) {
        return s.replace('’', '\'').replace('‑', '-').replace(' ', ' ').trim().toLowerCase(Locale.ROOT);
    }
}
