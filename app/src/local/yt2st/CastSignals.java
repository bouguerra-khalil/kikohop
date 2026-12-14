package local.yt2st;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * "Casting from phone": is a watch navigation a cast from a phone, and what is its queue?
 *
 * Signals, most reliable first:
 *  1. Lounge `loungeStatus` (sent to every remote at bind, so a 1-2 s snapshot is enough): its
 *     `devices` list holds the screen (LOUNGE_SCREEN) plus every connected REMOTE_CONTROL. A casting
 *     phone joins the lounge as REMOTE_CONTROL (pyytlounge tests/devices.py: app "android-phone-…",
 *     pairingType "dial"; iSponsorBlockTV ytlounge.py reads the same list). Any REMOTE_CONTROL other
 *     than KikoHop itself means a phone/browser is connected → treat the navigation as a cast.
 *     Limits: a phone that stays connected after casting makes remote-selected videos look like casts
 *     too; another always-connected Lounge client (e.g. iSponsorBlockTV) makes everything look cast.
 *  2. URL markers in the logged watch URL (WatchUrl.castMarkers: ctt, pairingCode, mdx…, vss_host,
 *     launch=remote) or on a launch navigation shortly before it. Unverified: YouTube TV may keep
 *     them out of the hash URL entirely. Used as an extra trigger only, never to rule a cast out.
 *
 * Queue (HOP WITH QUEUE): `nowPlaying.mdxExpandedReceiverVideoIdList` (comma-separated, the screen's
 * expanded queue; documented in MediaServiceCore lounge/CommandParams.java) with `currentIndex`,
 * then `playlistModified.videoIds` if YouTube sends it, then the `listId` (fetched like a playlist
 * when it is a public one; RQ…/TL… queue IDs cannot be fetched).
 *
 * Fed from LoungeClient.handle (worker thread); read on the main thread. Snapshot-only: the Lounge
 * is never kept connected for this (a connected remote makes YouTube block Shorts).
 */
final class CastSignals {

    static final String HOP = "hop", KEEP = "keep", QUEUE = "queue";

    static String mode(Context c) {
        String m = Status.prefs(c).getString("castMode", HOP);
        return KEEP.equals(m) || QUEUE.equals(m) ? m : HOP;
    }
    static void setMode(Context c, String m) { Status.prefs(c).edit().putString("castMode", m).apply(); }
    static String next(String m) { return HOP.equals(m) ? KEEP : KEEP.equals(m) ? QUEUE : HOP; }
    static String label(String m) { return KEEP.equals(m) ? "KEEP IN YOUTUBE" : QUEUE.equals(m) ? "HOP WITH QUEUE" : "HOP"; }

    // ---------------- lounge state (written by LoungeClient's thread) ----------------

    /** Other REMOTE_CONTROL devices in the last loungeStatus ("name (app)"), and when it arrived. */
    static volatile List<String> otherRemotes = Collections.emptyList();
    static volatile long statusAt = 0;

    /** Last nowPlaying with a videoId. */
    static volatile String npVideoId, npListId;
    static volatile int npIndex = -1;
    static volatile List<String> npExpanded = Collections.emptyList();
    /** The last nowPlaying carried mdxExpandedReceiverVideoIdList (YouTube sends it ~1 s after playback starts). */
    static volatile boolean npHasExpanded;
    static volatile long npAt = 0;

    /** Last playlistModified. */
    static volatile String pmListId;
    static volatile List<String> pmVideoIds = Collections.emptyList();
    static volatile long pmAt = 0;

    /** Cast markers seen on a non-watch YouTube TV navigation (e.g. the launch URL). */
    private static volatile String launchMarkers;
    private static volatile long launchMarkersAt = 0;
    private static final long LAUNCH_MARKER_MS = 60_000;

    static void noteLaunchMarkers(String markers) {
        launchMarkers = markers;
        launchMarkersAt = System.currentTimeMillis();
        Status.event("cast: launch URL markers " + markers);
    }

    /** Markers from a launch navigation within the last minute, or null. */
    static String recentLaunchMarkers() {
        return System.currentTimeMillis() - launchMarkersAt < LAUNCH_MARKER_MS ? launchMarkers : null;
    }

    /** Called for every Lounge event (LoungeClient.handle). ownId = KikoHop's own Lounge device ID. */
    static void onLoungeEvent(String type, JSONObject args, String ownId) {
        try {
            switch (type) {
                case "loungeStatus": {
                    java.util.LinkedHashMap<String, String> m = new java.util.LinkedHashMap<>();
                    JSONArray devices = new JSONArray(args == null ? "[]" : args.optString("devices", "[]"));
                    for (int i = 0; i < devices.length(); i++) {
                        JSONObject d = devices.optJSONObject(i);
                        if (d != null && "REMOTE_CONTROL".equals(d.optString("type"))) addRemote(m, d, ownId);
                    }
                    setRemotes(m);
                    statusAt = System.currentTimeMillis();
                    break;
                }
                // Sent when a remote joins/leaves (MediaServiceCore CommandItem / RemoteParams: id, name,
                // pairingType). Possibly only sent to the screen; harmless if remotes never get it.
                case "remoteConnected":
                    if (args != null) {
                        java.util.LinkedHashMap<String, String> m = new java.util.LinkedHashMap<>(remotes);
                        addRemote(m, args, ownId);
                        setRemotes(m);
                    }
                    break;
                case "remoteDisconnected":
                    if (args != null) {
                        java.util.LinkedHashMap<String, String> m = new java.util.LinkedHashMap<>(remotes);
                        m.remove(args.optString("id", ""));
                        setRemotes(m);
                    }
                    break;
                case "nowPlaying":
                    if (args == null || !args.has("videoId")) break;
                    npVideoId = args.optString("videoId");
                    npListId = emptyToNull(args.optString("listId", ""));
                    npIndex = parseInt(args.optString("currentIndex", ""), -1);
                    npExpanded = ids(args.optString("mdxExpandedReceiverVideoIdList", ""));
                    npHasExpanded = args.has("mdxExpandedReceiverVideoIdList");
                    npAt = System.currentTimeMillis();
                    break;
                case "playlistModified":
                    if (args == null) break;
                    pmListId = emptyToNull(args.optString("listId", ""));
                    pmVideoIds = ids(args.optString("videoIds", ""));
                    pmAt = System.currentTimeMillis();
                    break;
                default: break;
            }
        } catch (Exception ignored) {}
    }

    /** id → "name (app, pairingType)" of every REMOTE_CONTROL other than KikoHop. */
    private static volatile java.util.Map<String, String> remotes = new java.util.LinkedHashMap<>();

    private static void addRemote(java.util.Map<String, String> m, JSONObject d, String ownId) {
        String id = d.optString("id", "");
        String name = d.optString("name", "?");
        if (id.equals(ownId) || name.equals("KikoHop")) return;
        String app = d.optString("app", "");
        String pt = d.optString("pairingType", "");
        m.put(id.isEmpty() ? name : id, name + (app.isEmpty() ? "" : " (" + app + (pt.isEmpty() ? "" : ", " + pt) + ")"));
    }

    private static void setRemotes(java.util.Map<String, String> m) {
        remotes = m;
        otherRemotes = new ArrayList<>(m.values());
    }

    /** True once the full nowPlaying (with the expanded queue) for this video arrived since {@code since}. */
    static boolean queueKnown(String videoId, long since) {
        return npAt >= since && videoId.equals(npVideoId) && npHasExpanded;
    }

    /** True if a loungeStatus arrived at or after {@code since}. */
    static boolean statusSince(long since) { return statusAt >= since; }

    /**
     * The queue after {@code videoId} as reported by the TV (nowPlaying since {@code since}), or an
     * empty list. Index-based when currentIndex matches, else after the first occurrence.
     */
    static List<String> queueAfter(String videoId, long since) {
        List<String> src = Collections.emptyList();
        int idx = -1;
        if (npAt >= since && videoId.equals(npVideoId) && npExpanded.size() > 1) {
            src = npExpanded;
            idx = npIndex;
        } else if (pmAt >= since && pmVideoIds.size() > 1) {
            src = pmVideoIds;
        }
        if (src.isEmpty()) return src;
        int at = idx >= 0 && idx < src.size() && videoId.equals(src.get(idx)) ? idx : src.indexOf(videoId);
        if (at < 0) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (int i = at + 1; i < src.size(); i++) if (!src.get(i).equals(videoId) && !out.contains(src.get(i))) out.add(src.get(i));
        return out;
    }

    /** The cast's list ID (nowPlaying for this video, else playlistModified), or null. */
    static String listIdFor(String videoId, long since) {
        if (npAt >= since && videoId.equals(npVideoId) && npListId != null) return npListId;
        if (pmAt >= since && pmListId != null) return pmListId;
        return null;
    }

    private static List<String> ids(String csv) {
        if (csv == null || csv.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (String s : csv.split(",")) {
            s = s.trim();
            if (s.matches("[A-Za-z0-9_-]{11}")) out.add(s);
        }
        return out;
    }

    private static String emptyToNull(String s) { return s == null || s.isEmpty() ? null : s; }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Exception e) { return def; }
    }

    private CastSignals() {}
}
