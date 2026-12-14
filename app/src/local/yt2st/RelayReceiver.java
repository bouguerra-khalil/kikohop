package local.yt2st;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Receives video IDs from the adb-started log relay (relay/yt2st_relay.sh).
 * Protected by android.permission.DUMP in the manifest: only shell/system can send to it.
 */
public class RelayReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        if ("local.yt2st.COVER_PREVIEW".equals(i.getAction())) {   // adb-only: show the hopping screen for 5 s
            RedirectService s = RedirectService.instance;
            String v = i.getStringExtra("v");                       // optional video ID: preview with its thumbnail/title
            if (v != null && !v.matches("[A-Za-z0-9_-]{11}")) v = null;
            if (s != null) s.previewCover(5000, v);
            return;                                                 // not a relay heartbeat
        }
        boolean wasAlive = Status.relayAlive();
        Status.relayLastSeen = System.currentTimeMillis();
        if (!wasAlive) {
            Status.event("relay: active");
            LoungeClient.yieldToRelay();
        }
        if ("local.yt2st.VIDEO".equals(i.getAction())) {
            // Extras: v (what existing relays send), optional q (whole watch query, e.g. "v=ID&list=PL…")
            // or list / index. All go through the shared WatchUrl parser.
            String v = i.getStringExtra("v");
            RedirectService s = RedirectService.instance;
            WatchUrl w = WatchUrl.parseQueryString(i.getStringExtra("q"));
            if (w == null && v != null && v.matches("[A-Za-z0-9_-]{11}")) {
                String idx = i.getStringExtra("index");
                int index = -1;
                try { if (idx != null) index = Integer.parseInt(idx); } catch (NumberFormatException ignored) {}
                w = WatchUrl.of(v, -1, i.getStringExtra("list"), index);
            }
            if (w != null && s != null) s.onLogWatch(w);
        }
    }
}
