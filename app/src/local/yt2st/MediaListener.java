package local.yt2st;

import android.content.ComponentName;
import android.content.Context;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;

import java.util.List;

/**
 * Exists only so Android lets KikoHop see media sessions: SmartTube's playback state, video ID and
 * position, used by "When video ends". No notification content is read.
 * Enabled with: adb shell cmd notification allow_listener local.yt2st/local.yt2st.MediaListener 0
 */
public class MediaListener extends NotificationListenerService {

    /** SmartTube's media controller, or null (not playing, or listener access not granted). */
    static MediaController smartTube(Context c) {
        try {
            MediaSessionManager m = (MediaSessionManager) c.getSystemService(Context.MEDIA_SESSION_SERVICE);
            List<MediaController> list = m.getActiveSessions(new ComponentName(c, MediaListener.class));
            for (MediaController mc : list) {
                for (String p : RedirectService.SMARTTUBE_PKGS) if (p.equals(mc.getPackageName())) return mc;
            }
        } catch (SecurityException notGranted) {
            Status.mediaAccess = false;
            return null;
        }
        Status.mediaAccess = true;
        return null;
    }

    /** Current position in seconds, extrapolated from the last update; -1 if unknown. */
    static double positionSec(MediaController mc) {
        return positionSec(mc == null ? null : mc.getPlaybackState());
    }

    static double positionSec(PlaybackState s) {
        if (s == null || s.getPosition() < 0) return -1;
        long pos = s.getPosition();
        if (s.getState() == PlaybackState.STATE_PLAYING) {
            pos += (long) ((SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime()) * s.getPlaybackSpeed());
        }
        return pos / 1000.0;
    }

    static boolean isPlaying(MediaController mc) {
        PlaybackState s = mc == null ? null : mc.getPlaybackState();
        return s != null && s.getState() == PlaybackState.STATE_PLAYING;
    }
}
