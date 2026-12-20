package local.yt2st;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;

/**
 * Installs SmartTube when it is missing, from SmartTube's own latest stable release on GitHub.
 * Android asks the user to confirm a first install of another app; KikoHop shows that prompt only
 * while one of its screens is in front (installs are started from the status screen or setup).
 */
final class SmartTubeInstaller {
    static final String URL = "https://github.com/yuliskov/SmartTube/releases/download/latest/smarttube_stable.apk";
    static final String ACTION_STATUS = "local.yt2st.SMARTTUBE_INSTALL_STATUS";
    private static final String FILE = "smarttube_stable.apk";
    private static final int ATTEMPTS = 3;

    /** Short user-facing state while an install runs or after it ended; null = nothing to report. */
    static volatile String progress;
    private static volatile boolean busy, afterPermission, autoTried;

    private SmartTubeInstaller() {}

    /** Installed SmartTube package, or null. */
    static String installedPackage(Context c) {
        PackageManager pm = c.getPackageManager();
        for (String p : RedirectService.SMARTTUBE_PKGS) {
            try { pm.getPackageInfo(p, 0); return p; } catch (PackageManager.NameNotFoundException ignored) {}
        }
        return null;
    }

    static boolean missing(Context c) { return installedPackage(c) == null; }
    static boolean busy() { return busy; }

    /**
     * Called when a KikoHop screen comes to the front. The first time in this process that
     * SmartTube is missing, starts the install by itself; afterwards the user presses Install.
     * Also continues an install that was waiting for "Install unknown apps".
     */
    static void onScreenResumed(Activity a) {
        if (afterPermission) {
            afterPermission = false;
            if (a.getPackageManager().canRequestPackageInstalls()) {
                Status.event("smarttube: \"Install unknown apps\" allowed");
                start(a);
            } else {
                progress = "Not allowed to install apps — press Install to retry";
            }
            return;
        }
        if (!missing(a)) {
            if (progress != null && !busy && progress.startsWith("SmartTube installed")) return;
            if (!busy) progress = null;
            return;
        }
        if (!autoTried && !busy) {
            autoTried = true;
            Status.event("smarttube: not installed; installing the latest release");
            install(a);
        }
    }

    /** Install button. */
    static void install(Activity a) {
        if (busy) return;
        if (!missing(a)) { progress = "SmartTube is already installed"; return; }
        if (!a.getPackageManager().canRequestPackageInstalls()) {
            afterPermission = true;
            progress = "Allow \"Install unknown apps\" for KikoHop, then come back";
            Status.event("smarttube: allow KikoHop under \"Install unknown apps\", then press Back");
            if (Updater.openUnknownSourcesSettings(a)) return;
            afterPermission = false;   // no settings screen: Android's installer explains it instead
        }
        start(a);
    }

    private static void start(Context ctx) {
        synchronized (SmartTubeInstaller.class) {
            if (busy) return;
            busy = true;
        }
        Context c = ctx.getApplicationContext();
        progress = "Downloading SmartTube…";
        new Thread(() -> {
            try {
                File f = null;
                IOException last = null;
                for (int i = 1; i <= ATTEMPTS && f == null; i++) {
                    try {
                        f = download(c);
                    } catch (IOException e) {
                        last = e;
                        Status.event("smarttube: download attempt " + i + " failed: " + Updater.msg(e));
                        if (i < ATTEMPTS) {
                            progress = "Download failed — retrying (" + (i + 1) + "/" + ATTEMPTS + ")…";
                            Thread.sleep(3000L * i);
                        }
                    }
                }
                if (f == null) throw last;
                String pkg = verify(c, f);
                Status.event("smarttube: downloaded " + (f.length() / 1024 / 1024) + " MB (" + pkg + "); installing…");
                progress = "Installing SmartTube…";
                commit(c, f, pkg);
            } catch (Exception e) {
                progress = "SmartTube install failed: " + Updater.msg(e) + " — press Install to retry";
                Status.event("smarttube: install failed: " + Updater.msg(e));
                deleteDownloads(c);
                busy = false;
            }
        }, "kikohop-smarttube-install").start();
    }

    private static File download(Context c) throws IOException {
        File dir = new File(c.getFilesDir(), "smarttube");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        File part = new File(dir, FILE + ".part"), out = new File(dir, FILE);
        out.delete();
        HttpURLConnection conn = Updater.open(URL, "application/octet-stream", c);
        long total = conn.getContentLengthLong(), done = 0;
        int lastPct = -1;
        try (InputStream in = conn.getInputStream(); OutputStream os = new FileOutputStream(part)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                done += n;
                if (done > 200_000_000) throw new IOException("download too large");
                int pct = total > 0 ? (int) (done * 100 / total) : -1;
                if (pct != lastPct) {
                    lastPct = pct;
                    progress = pct >= 0 ? "Downloading SmartTube " + pct + "%" : "Downloading SmartTube " + (done / 1024 / 1024) + " MB";
                }
            }
        } finally {
            conn.disconnect();
        }
        if (done == 0) throw new IOException("empty download");
        if (total > 0 && done != total) throw new IOException("incomplete download (" + done + " of " + total + " bytes)");
        if (!part.renameTo(out)) throw new IOException("cannot save the download");
        return out;
    }

    /** Accepts only an APK whose package is one of SmartTube's. Returns the package name. */
    private static String verify(Context c, File f) throws IOException {
        PackageInfo apk = c.getPackageManager().getPackageArchiveInfo(f.getAbsolutePath(), 0);
        if (apk == null) throw new IOException("the download is not a valid APK");
        for (String p : RedirectService.SMARTTUBE_PKGS) if (p.equals(apk.packageName)) return apk.packageName;
        throw new IOException("the APK is " + apk.packageName + ", not SmartTube");
    }

    private static void commit(Context c, File f, String pkg) throws IOException {
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        sp.setAppPackageName(pkg);
        sp.setSize(f.length());
        int id = pi.createSession(sp);
        PackageInstaller.Session s = pi.openSession(id);
        try {
            try (OutputStream out = s.openWrite("base.apk", 0, f.length()); InputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                s.fsync(out);
            }
            Intent cb = new Intent(c, Receiver.class).setAction(ACTION_STATUS);
            int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            s.commit(PendingIntent.getBroadcast(c, id, cb, fl).getIntentSender());
        } catch (IOException | RuntimeException e) {
            try { s.abandon(); } catch (Exception ignored) {}
            throw e;
        } finally {
            s.close();
        }
    }

    private static void deleteDownloads(Context c) {
        File[] fs = new File(c.getFilesDir(), "smarttube").listFiles();
        if (fs != null) for (File f : fs) f.delete();
    }

    /** PackageInstaller session result (not exported; delivered through our own PendingIntent). */
    public static final class Receiver extends BroadcastReceiver {
        @SuppressWarnings("deprecation")
        @Override public void onReceive(Context c, Intent i) {
            int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm == null) { fail(c, "no confirmation screen"); return; }
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    c.startActivity(confirm);
                    progress = "Confirm the SmartTube install on screen";
                    Status.event("smarttube: confirm the install on screen");
                } catch (Exception e) {
                    fail(c, "could not show the confirmation: " + Updater.msg(e));
                }
                return;   // still busy: the final result arrives here later
            }
            busy = false;
            deleteDownloads(c);
            if (st == PackageInstaller.STATUS_SUCCESS) {
                progress = "SmartTube installed";
                Status.event("smarttube: installed");
            } else if (st == PackageInstaller.STATUS_FAILURE_ABORTED) {
                progress = "SmartTube install cancelled — press Install to retry";
                Status.event("smarttube: install cancelled");
            } else {
                String m = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                fail(c, m == null ? "status " + st : m);
            }
        }

        private static void fail(Context c, String why) {
            busy = false;
            deleteDownloads(c);
            progress = "SmartTube install failed: " + why + " — press Install to retry";
            Status.event("smarttube: install failed: " + why);
        }
    }
}
