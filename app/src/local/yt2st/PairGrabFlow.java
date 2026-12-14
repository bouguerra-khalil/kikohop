package local.yt2st;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.widget.Toast;

/**
 * The "pair KikoHop with wireless debugging" flow shared by the long-press on "Wireless debugging"
 * (MainActivity) and the setup wizard (SetupActivity): switch wireless debugging on (when allowed),
 * arm {@link PairingCodeGrabber}, open Developer options; KikoHop's accessibility service then clicks
 * "Wireless debugging" > "Pair device with pairing code", reads the code and pairs in the background.
 *
 * Google TV rule (verified): Settings cancels pairing as soon as another activity comes to the front,
 * so nothing here brings KikoHop forward until {@link SelfAdb#pair} has returned. Only then is the
 * calling screen ({@code returnTo}) brought back.
 */
final class PairGrabFlow {
    private static final String ADB_WIFI = "adb_wifi_enabled";

    /** One status line for the screen that started the grab; holds the code only until pairing ends. */
    private static volatile String line;
    private static volatile long lineAt;

    /** Screen brought back after the last pairing, and when (SelfGrant reopens it after a restart). */
    static volatile Class<?> returnedTo;
    static volatile long returnedAt;

    private PairGrabFlow() {}

    /** Current status line, or null (expired lines are dropped: a code only lives while Settings' screen is open). */
    static String line() {
        String l = line;
        if (l != null && System.currentTimeMillis() - lineAt > PairingCodeGrabber.ARM_MS
                && !l.startsWith("Paired")) {
            line = l = null;
        }
        return l;
    }

    private static void setLine(String l) { line = l; lineAt = System.currentTimeMillis(); }

    /** True while a grab is armed or the pairing it started is still running. */
    static boolean busy() {
        String l = line();
        return PairingCodeGrabber.isArmed() || (l != null && l.endsWith("pairing…"));
    }

    /**
     * Starts the grab from {@code a}; {@code returnTo} is brought back to the front once pairing has
     * finished (successfully or not). Returns false when the accessibility service is off.
     */
    static boolean start(Activity a, Class<? extends Activity> returnTo) {
        boolean wifiOn = Settings.Global.getInt(a.getContentResolver(), ADB_WIFI, 0) == 1;
        if (!wifiOn && a.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS")
                == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try {
                Settings.Global.putInt(a.getContentResolver(), ADB_WIFI, 1);
                Status.event("wireless debugging switched on");
            } catch (SecurityException e) {
                Status.event("could not switch wireless debugging: " + e.getMessage());
            }
        }
        boolean armed = PairingCodeGrabber.arm(a, true, new Listener(a.getApplicationContext(), returnTo));
        if (armed) {
            setLine("Opening Wireless debugging › Pair device with pairing code…");
        } else {
            setLine("Turn on KikoHop's accessibility service to read the pairing code automatically");
            Toast.makeText(a, "KikoHop's accessibility service is off: open the pairing screen and type the code",
                    Toast.LENGTH_LONG).show();
        }
        try {
            a.startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        } catch (Exception e) {
            PairingCodeGrabber.disarm("Developer options not available");
            a.startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
        return armed;
    }

    /** Gets the grabbed code while Settings' pairing screen is still in front, then pairs. */
    private static final class Listener implements PairingCodeGrabber.Listener {
        private final Context app;
        private final Class<? extends Activity> returnTo;

        Listener(Context app, Class<? extends Activity> returnTo) { this.app = app; this.returnTo = returnTo; }

        @Override public void onPairingInfo(String code, String host, int port) {
            String where = (host != null ? host : "this TV") + (port > 0 ? ":" + port : " (port: mDNS)");
            setLine("Pairing code " + code + "  ·  " + where + "  —  pairing…");
            Toast.makeText(app, "KikoHop read the pairing code — pairing…", Toast.LENGTH_SHORT).show();
            // Pair right away, off the main thread: TvSettings stops the pairing server as soon as
            // its pairing screen is left, so KikoHop must not come to the front before this ends.
            new Thread(() -> {
                try {
                    SelfAdb.pair(app, code, host, port);   // logs "self-ADB: paired with ..." itself
                    setLine("Paired ✓  (" + where + ")");
                } catch (Throwable t) {
                    Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
                    Status.event("self-ADB: pairing failed: " + c.getMessage());
                    setLine("Pairing failed: " + c.getMessage());
                }
                Context ctx = RedirectService.instance != null ? RedirectService.instance : app;
                returnedTo = returnTo;
                returnedAt = System.currentTimeMillis();
                try {
                    ctx.startActivity(new Intent(ctx, returnTo)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                } catch (Exception ignored) {}
            }, "pairgrab").start();
        }

        @Override public void onGrabStatus(String status) {
            String l = line;
            if (l != null && (l.startsWith("Paired") || l.startsWith("Pairing"))) return;
            setLine("Pairing code not read: " + status);
        }
    }
}
