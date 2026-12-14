package local.yt2st;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.provider.Settings;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Log source 0 ("self-ADB"): KikoHop connects to the TV's own adbd (wireless debugging) with a key
 * it paired once, and runs logcat as the adb shell user, so no log-access prompt is needed after a
 * reboot and no computer either. Wireless debugging is switched on with WRITE_SECURE_SETTINGS.
 * Video IDs go through the same path as the adb relay.
 */
final class SelfAdb extends Thread {
    /** Only lines logged after the stream starts (no replay of an old "Navigated to ...watch" line). */
    private static final String SERVICE =
            "shell:logcat -v brief -T \"$(date '+%m-%d %H:%M:%S.000')\" cobalt:I '*:S'";
    private static final Pattern NAV = Pattern.compile("Navigated to https://www\\.youtube\\.com/tv#/watch\\?(\\S*)");
    private static final Pattern VID = Pattern.compile("(?:^|&)v=([A-Za-z0-9_-]{11})");
    private static final Pattern T = Pattern.compile("(?:^|&)t=(\\d+)");
    private static final String ADB_WIFI = "adb_wifi_enabled";
    private static final String CONNECT_TYPE = "_adb-tls-connect._tcp", PAIRING_TYPE = "_adb-tls-pairing._tcp";

    private static volatile SelfAdb current;
    private static volatile long startedAt;

    private final Context ctx;
    private volatile boolean running = true;
    private volatile AdbConnection conn;

    private SelfAdb(Context c) {
        super("yt2st-selfadb");
        ctx = c.getApplicationContext();
        setDaemon(true);
    }

    static synchronized void launch(Context c) {
        if (current != null) return;
        startedAt = System.currentTimeMillis();
        current = new SelfAdb(c);
        current.start();
    }

    static synchronized void shutdown() {
        SelfAdb s = current;
        current = null;
        if (s == null) return;
        s.running = false;
        AdbConnection c = s.conn;
        if (c != null) c.close();
        s.interrupt();
    }

    /** Wake the loop now (after pairing). */
    static void poke() {
        SelfAdb s = current;
        if (s != null) s.interrupt();
    }

    static boolean isPaired(Context c) { return Status.prefs(c).getBoolean("selfAdbPaired", false); }

    /** Paired but not connected yet, shortly after start: the boot fallback should wait for us. */
    static boolean startingUp(Context c) {
        return current != null && isPaired(c) && !Status.selfAdbAlive()
                && System.currentTimeMillis() - startedAt < 90_000;
    }

    private static File keyDir(Context c) { return new File(c.getFilesDir(), "adb"); }

    private static String deviceName() { return "KikoHop@" + Build.MODEL.replace(' ', '_'); }

    // ---------------- main loop ----------------

    @Override public void run() {
        long backoff = 3000;
        int refusals = 0;
        while (running) {
            if (!isPaired(ctx)) {
                Status.selfAdbState = "not paired";
                sleepQuietly(300_000);
                continue;
            }
            String why = ensureWirelessDebugging(ctx);
            if (why != null) {
                Status.selfAdbState = why;
                sleepQuietly(backoff);
                backoff = Math.min(backoff * 2, 60_000);
                continue;
            }
            int port = findConnectPort();
            if (port <= 0) {
                Status.selfAdbState = "waiting for adbd (wireless debugging port not found yet)";
                sleepQuietly(backoff);
                backoff = Math.min(backoff * 2, 60_000);
                continue;
            }
            try {
                AdbKey key = AdbKey.loadOrCreate(keyDir(ctx));
                AdbConnection c = AdbConnection.open(key, "127.0.0.1", port);
                conn = c;
                try {
                    Status.prefs(ctx).edit().putInt("selfAdbPort", port).apply();
                    refusals = 0;
                    BufferedReader r = new BufferedReader(new InputStreamReader(c.openStream(SERVICE)), 8192);
                    Status.selfAdbLastSeen = System.currentTimeMillis();
                    Status.selfAdbStreaming = true;
                    Status.selfAdbState = "connected (port " + port + ")";
                    Status.event("self-ADB: connected to the TV's adbd");
                    SelfGrant.afterConnect(ctx);   // setup: re-apply missing grants (quiet when all granted)
                    LoungeClient.yieldToRelay();
                    backoff = 3000;
                    String line;
                    while (running && (line = r.readLine()) != null) {
                        Status.selfAdbLastSeen = System.currentTimeMillis();
                        onLine(line);
                    }
                    if (running) Status.event("self-ADB: stream ended; reconnecting");
                } finally {
                    Status.selfAdbStreaming = false;
                    conn = null;
                    c.close();
                }
            } catch (Exception e) {
                String msg = String.valueOf(e.getMessage());
                if (msg.contains("refused our key")) {
                    refusals++;
                    Status.selfAdbState = "the TV refused KikoHop's key — pair again (Wireless debugging › Pair device)";
                    if (refusals == 1) Status.event("self-ADB: key refused (pairing removed or expired?)");
                    if (refusals >= 3) backoff = 300_000;
                } else {
                    Status.selfAdbState = "error: " + msg;
                }
            }
            if (!running) break;
            sleepQuietly(backoff);
            backoff = Math.min(backoff * 2, 60_000);
        }
        Status.selfAdbStreaming = false;
        Status.selfAdbState = "stopped";
    }

    private void onLine(String line) {
        if (!line.contains("cobalt")) return;
        Status.logLinesSeen++;
        Status.logLastLineAt = System.currentTimeMillis();
        Matcher m = NAV.matcher(line);
        if (!m.find()) return;
        Matcher v = VID.matcher(m.group(1));
        if (!v.find()) return;
        Matcher t = T.matcher(m.group(1));
        int start = t.find() ? Integer.parseInt(t.group(1)) : -1;
        Status.event("self-ADB: saw " + v.group(1));
        RedirectService s = RedirectService.instance;
        if (s != null) s.onLogVideo(v.group(1), start);
    }

    /** Returns null when wireless debugging is on, otherwise why it is not. */
    static String ensureWirelessDebugging(Context c) {
        if (Settings.Global.getInt(c.getContentResolver(), ADB_WIFI, 0) == 1) return null;
        if (c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != android.content.pm.PackageManager.PERMISSION_GRANTED)
            return "wireless debugging is off (grant WRITE_SECURE_SETTINGS so KikoHop can switch it on)";
        try {
            Settings.Global.putInt(c.getContentResolver(), ADB_WIFI, 1);
        } catch (SecurityException e) {
            return "cannot switch on wireless debugging: " + e.getMessage();
        }
        // Android resets it to 0 at once when the TV is not on a trusted Wi-Fi network yet.
        sleepQuietly(2000);
        if (Settings.Global.getInt(c.getContentResolver(), ADB_WIFI, 0) == 1) {
            Status.event("self-ADB: switched wireless debugging on");
            return null;
        }
        return "wireless debugging did not stay on (Wi-Fi not connected yet, or network not trusted)";
    }

    private int findConnectPort() {
        int last = Status.prefs(ctx).getInt("selfAdbPort", 0);
        if (last > 0 && portOpen(last)) return last;
        return discover(ctx, CONNECT_TYPE, 8000);
    }

    private static boolean portOpen(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 1000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // ---------------- pairing (called from the status screen, off the main thread) ----------------

    /**
     * Pairs KikoHop with this TV's adbd. {@code input}: the 6-digit code, optionally followed by
     * the pairing port ("123456 41234"); without a port it is found over mDNS.
     */
    static String pair(Context c, String input) throws Exception {
        String[] parts = input.trim().split("[^0-9]+");
        String code = parts.length > 0 ? parts[0] : "";
        int port = parts.length > 1 && !parts[1].isEmpty() ? Integer.parseInt(parts[1]) : 0;
        return pair(c, code, "127.0.0.1", port);
    }

    /**
     * Pairs KikoHop with this TV's adbd (blocking, network: call off the main thread).
     * @param code the 6-digit code shown in "Pair device with pairing code"
     * @param host the TV's own address as shown in that dialog, or "127.0.0.1" (null = loopback)
     * @param port the pairing port shown in that dialog; 0 = find it over mDNS
     * @return adbd's GUID on success; throws with a readable message otherwise
     */
    static String pair(Context c, String code, String host, int port) throws Exception {
        if (code == null || !code.matches("\\d{6}")) throw new IllegalArgumentException("enter the 6-digit pairing code");
        String why = ensureWirelessDebugging(c);
        if (why != null) throw new IllegalStateException(why);
        if (port <= 0) port = discover(c, PAIRING_TYPE, 8000);
        if (port <= 0) throw new IllegalStateException("pairing service not found: the \"Pair device with pairing code\" dialog must stay open");
        AdbKey key = AdbKey.loadOrCreate(keyDir(c));
        String guid = AdbPairing.pair(key, host == null || host.isEmpty() ? "127.0.0.1" : host, port, code, deviceName());
        Status.prefs(c).edit().putBoolean("selfAdbPaired", true).remove("selfAdbPort").apply();
        Status.event("self-ADB: paired with " + guid);
        poke();
        return guid;
    }

    // ---------------- one-shot shell commands (SelfGrant, setup wizard) ----------------

    /**
     * Runs one shell command as the adb shell user (uid 2000) over a separate, short connection and
     * returns its output (stdout and stderr). Blocking network call: never on the main thread.
     * Works without the accessibility service: it only needs the pairing key and wireless debugging.
     */
    static String exec(Context c, String cmd, long timeoutMs) throws Exception {
        if (!isPaired(c)) throw new IllegalStateException("KikoHop is not paired with wireless debugging yet");
        String why = ensureWirelessDebugging(c);
        if (why != null) throw new IllegalStateException(why);
        int port = Status.prefs(c).getInt("selfAdbPort", 0);
        if (port <= 0 || !portOpen(port)) port = discover(c, CONNECT_TYPE, 8000);
        if (port <= 0) throw new IllegalStateException("wireless debugging port not found");
        AdbConnection conn = AdbConnection.open(AdbKey.loadOrCreate(keyDir(c)), "127.0.0.1", port);
        Thread watchdog = new Thread(() -> {
            try { Thread.sleep(timeoutMs); conn.close(); } catch (InterruptedException ignored) {}
        }, "yt2st-selfadb-exec");
        watchdog.setDaemon(true);
        watchdog.start();
        try {
            java.io.InputStream in = conn.openStream("shell:" + cmd);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0 && out.size() < 64 * 1024) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } finally {
            watchdog.interrupt();
            conn.close();
        }
    }

    // ---------------- mDNS ----------------

    /** Finds the port of an adb mDNS service advertised by this device; -1 if none within the timeout. */
    static int discover(Context c, String type, long timeoutMs) {
        NsdManager nsd = (NsdManager) c.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return -1;
        AtomicInteger port = new AtomicInteger(-1);
        CountDownLatch done = new CountDownLatch(1);
        ArrayDeque<NsdServiceInfo> queue = new ArrayDeque<>();
        boolean[] resolving = {false};

        class Resolver implements NsdManager.ResolveListener {
            void next() {
                synchronized (queue) {
                    if (resolving[0] || queue.isEmpty() || done.getCount() == 0) return;
                    resolving[0] = true;
                    nsd.resolveService(queue.poll(), this);
                }
            }
            @Override public void onResolveFailed(NsdServiceInfo info, int err) {
                synchronized (queue) { resolving[0] = false; }
                next();
            }
            @Override public void onServiceResolved(NsdServiceInfo info) {
                synchronized (queue) { resolving[0] = false; }
                if (isLocal(info.getHost())) {
                    port.set(info.getPort());
                    done.countDown();
                } else next();
            }
        }
        Resolver resolver = new Resolver();
        NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String t, int e) { done.countDown(); }
            @Override public void onStopDiscoveryFailed(String t, int e) {}
            @Override public void onDiscoveryStarted(String t) {}
            @Override public void onDiscoveryStopped(String t) {}
            @Override public void onServiceLost(NsdServiceInfo i) {}
            @Override public void onServiceFound(NsdServiceInfo i) {
                synchronized (queue) { queue.add(i); }
                resolver.next();
            }
        };
        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, dl);
            done.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        } finally {
            try { nsd.stopServiceDiscovery(dl); } catch (Exception ignored) {}
        }
        return port.get();
    }

    private static boolean isLocal(InetAddress a) {
        if (a == null) return false;
        if (a.isLoopbackAddress()) return true;
        try { return NetworkInterface.getByInetAddress(a) != null; } catch (Exception e) { return false; }
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
