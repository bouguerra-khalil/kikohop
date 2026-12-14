package local.yt2st;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Self-ADB pairing without leaving the pairing dialog (bringing KikoHop to the front closes it on
 * Google TV). Protected by android.permission.DUMP: only shell/system can send.
 *   adb shell am broadcast -a local.yt2st.ADB_PAIR -n local.yt2st/.SelfAdbPairReceiver --es code 123456 [--ei port 41234]
 */
public class SelfAdbPairReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String code = i.getStringExtra("code");
        int port = i.getIntExtra("port", 0);
        String host = i.getStringExtra("host");
        PendingResult pr = goAsync();
        Context app = c.getApplicationContext();
        Status.event("self-ADB: pairing…");
        new Thread(() -> {
            try {
                SelfAdb.pair(app, code, host, port);
            } catch (Exception e) {
                Status.event("self-ADB: pairing failed: " + e.getMessage());
            } finally {
                pr.finish();
            }
        }, "yt2st-adbpair").start();
    }
}
