package local.yt2st;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * "Keep playlists": which list IDs are worth handing to SmartTube, and the videos after the current one.
 *
 * Why not just add &list= to SmartTube's URL: SmartTube's SplashPresenter (32.80 and current master)
 * checks `list` BEFORE `v` and, when present, opens the playlist as a browse grid
 * (ChannelUploadsPresenter.openChannel) and ignores the video, so the hop would stop playing anything.
 * The intent path never sets a playlist on the played Video (PlaybackPresenter.openVideo(videoId, …)).
 * What SmartTube does accept is `add_to_queue` (SplashPresenter.addToPlaybackQueue, SmartTube ≥ 32.70):
 * while its player shows a video, a VIEW intent with that extra appends the video to the playback
 * queue, and its default playback mode (PLAYBACK_MODE_ALL → loadNext → SuggestionsController.getNext)
 * plays queued videos before suggestions. So KikoHop fetches the list and queues the next videos
 * (SmartTubeQueue does the queuing).
 *
 * Per prefix (YouTube list IDs):
 *  - PL… playlists, OLAK5uy_… albums, UU… uploads, FL…, RD… mixes/radio (RDCLAK…, RDAMVM…, RD+id):
 *    fetched anonymously from YouTube's watch-next API (the same data the web player shows). Checked
 *    from a computer: a public PL returned 49 of 57 items with currentIndex, an RD mix 25 items.
 *  - RQ…: YouTube TV's own remote/"lounge" queue (it is the queueId in loungeStatus). For a video
 *    picked with the remote it holds only that video (nowPlaying.mdxExpandedReceiverVideoIdList and
 *    hasNext=false in our Lounge capture), and the API returns no playlist for it. Skipped.
 *  - TL…: temporary session queues (web/phone "queue"). Not fetchable without that session. Skipped.
 *  - WL (Watch later), LL (Liked), LM (liked music): private, the anonymous API returns no playlist.
 *    Skipped. Private PL… playlists fail the same way (nothing is queued).
 */
final class PlaylistQueue {

    static boolean keepPlaylists(Context c) { return Status.prefs(c).getBoolean("keepPlaylists", true); }
    static void setKeepPlaylists(Context c, boolean on) { Status.prefs(c).edit().putBoolean("keepPlaylists", on).apply(); }

    /** Queue at most this many videos (SmartTube keeps 50 queue/history items on low-RAM devices). */
    static final int MAX_QUEUE = 25;

    /** Why this list is not fetched, or null to fetch it. Silent (no reason shown) for RQ…. */
    static String skipReason(String listId) {
        if (listId == null || listId.length() < 2) return "no list";
        if (listId.startsWith("RQ")) return "";   // the TV's own remote queue: expected, not worth a log line
        if (listId.startsWith("TL")) return "temporary queue (TL…), not readable outside its session";
        if (listId.equals("WL") || listId.equals("LL") || listId.equals("LM"))
            return "private list (Watch later / Liked), needs your account";
        return null;
    }

    private static final String NEXT_URL = "https://www.youtube.com/youtubei/v1/next?prettyPrint=false";
    private static final String CLIENT_VERSION = "2.20241126.01.00";

    /** Videos after {@code videoId} in {@code listId} (network; call off the main thread). */
    static List<String> fetchAfter(String videoId, String listId) throws Exception {
        JSONObject client = new JSONObject().put("clientName", "WEB").put("clientVersion", CLIENT_VERSION).put("hl", "en");
        JSONObject body = new JSONObject()
                .put("context", new JSONObject().put("client", client))
                .put("videoId", videoId)
                .put("playlistId", listId);
        HttpURLConnection c = (HttpURLConnection) new URL(NEXT_URL).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(8000);
        c.setDoOutput(true);
        c.setRequestMethod("POST");
        c.setRequestProperty("Content-Type", "application/json");
        try {
            try (OutputStream o = c.getOutputStream()) { o.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            return parseNext(readAll(c.getInputStream()), videoId);
        } finally {
            c.disconnect();
        }
    }

    /**
     * contents.twoColumnWatchNextResults.playlist.playlist: currentIndex + contents[].playlistPanelVideoRenderer.videoId
     * (unavailable entries use another renderer and are skipped). Empty if the response has no playlist
     * (private list, unknown ID).
     */
    static List<String> parseNext(String json, String videoId) throws Exception {
        List<String> out = new ArrayList<>();
        JSONObject pl = new JSONObject(json).optJSONObject("contents");
        pl = pl == null ? null : pl.optJSONObject("twoColumnWatchNextResults");
        pl = pl == null ? null : pl.optJSONObject("playlist");
        pl = pl == null ? null : pl.optJSONObject("playlist");
        if (pl == null) return out;
        JSONArray items = pl.optJSONArray("contents");
        if (items == null) return out;
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            JSONObject r = it == null ? null : it.optJSONObject("playlistPanelVideoRenderer");
            ids.add(r == null ? null : r.optString("videoId", null));
        }
        int cur = pl.optInt("currentIndex", -1);
        if (cur < 0 || cur >= ids.size() || !videoId.equals(ids.get(cur))) cur = ids.indexOf(videoId);
        if (cur < 0) return out;
        for (int i = cur + 1; i < ids.size() && out.size() < MAX_QUEUE; i++) {
            String id = ids.get(i);
            if (id != null && id.matches("[A-Za-z0-9_-]{11}") && !id.equals(videoId) && !out.contains(id)) out.add(id);
        }
        return out;
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private PlaylistQueue() {}
}
