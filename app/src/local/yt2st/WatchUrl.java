package local.yt2st;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One YouTube TV watch navigation, parsed from Cobalt's log line (shared by every log source:
 * LogWatcher, SelfAdb, RelayReceiver):
 *   I cobalt : ... Navigated to https://www.youtube.com/tv#/watch?v=ID[&list=LIST][&index=N][&...]
 * Seen on the TV: watch?v=aqz-KE-bpKQ&list=RQYuRwbUyyVdEf4rAKnrWL9tGGhU8 (RQ… = the TV's own queue).
 * A launch query before the hash (tv?pairingCode=…&theme=cl#/watch?v=…) is accepted too: that is
 * how a DIAL/cast launch would look (unverified on this TV; see CastSignals).
 */
final class WatchUrl {
    private static final Pattern NAV = Pattern.compile(
            "Navigated to https://www\\.youtube\\.com/tv(?:\\?([^#\\s]*))?#/watch\\?(\\S*)");
    /** Any other YouTube TV navigation (home, launch, …): only read for cast launch markers. */
    private static final Pattern ANY_NAV = Pattern.compile("Navigated to https://www\\.youtube\\.com/tv(\\S*)");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    private static final Pattern LIST = Pattern.compile("[A-Za-z0-9_-]{2,64}");

    final String videoId;
    /** t= in seconds, or -1. */
    final int startSec;
    /** list= (playlist / mix / queue ID), or null. */
    final String listId;
    /** index= as logged (YouTube's web URLs use 1-based), or -1. */
    final int index;
    /** Every parameter of the watch query, plus the launch query before '#', in order. */
    final Map<String, String> params;
    /** Cast markers found in the URL (e.g. "ctt,pairingCode"), or null. */
    final String castMarkers;

    private WatchUrl(String videoId, int startSec, String listId, int index, Map<String, String> params, String castMarkers) {
        this.videoId = videoId;
        this.startSec = startSec;
        this.listId = listId;
        this.index = index;
        this.params = params;
        this.castMarkers = castMarkers;
    }

    /** For sources that only know the ID (relay without the query). */
    static WatchUrl of(String videoId, int startSec, String listId, int index) {
        String l = listId != null && LIST.matcher(listId).matches() ? listId : null;
        return new WatchUrl(videoId, startSec, l, index, new LinkedHashMap<>(), null);
    }

    /**
     * Parses a Cobalt log line. Returns null unless it is a watch navigation with a valid video ID.
     * Non-watch navigations carrying cast launch markers are noted in CastSignals.
     */
    static WatchUrl parseLogLine(String line) {
        if (line == null || !line.contains("Navigated to")) return null;
        Matcher m = NAV.matcher(line);
        if (!m.find()) {
            Matcher a = ANY_NAV.matcher(line);
            if (a.find()) {
                Status.ytOtherNavAt = android.os.SystemClock.elapsedRealtime();   // left a watch page
                String markers = castMarkers(parseQuery(a.group(1).replace('#', '&').replaceFirst("^[^?&]*[?&]?", "")));
                if (markers != null) CastSignals.noteLaunchMarkers(markers);
            }
            return null;
        }
        Status.ytWatchNavAt = android.os.SystemClock.elapsedRealtime();
        Map<String, String> p = new LinkedHashMap<>();
        if (m.group(1) != null) p.putAll(parseQuery(m.group(1)));
        p.putAll(parseQuery(m.group(2)));
        return fromParams(p);
    }

    /** Parses a bare watch query ("v=ID&list=…"), e.g. sent by the adb relay. */
    static WatchUrl parseQueryString(String query) {
        return query == null ? null : fromParams(parseQuery(query));
    }

    private static WatchUrl fromParams(Map<String, String> p) {
        String v = p.get("v");
        if (v == null || !ID.matcher(v).matches()) return null;
        int t = parseSeconds(p.get("t"));
        String list = p.get("list");
        if (list != null && !LIST.matcher(list).matches()) list = null;
        int idx = -1;
        try { if (p.get("index") != null) idx = Integer.parseInt(p.get("index")); } catch (NumberFormatException ignored) {}
        return new WatchUrl(v, t, list, idx, p, castMarkers(p));
    }

    /** Parameter names other than the usual v/t/list/index (logged as evidence, see README test plan). */
    String extraKeys() {
        StringBuilder sb = new StringBuilder();
        for (String k : params.keySet()) {
            if (k.equals("v") || k.equals("t") || k.equals("list") || k.equals("index")) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(k);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /**
     * URL parameters that only a cast / MDX hand-off should carry. From YouTube's MDX protocol:
     * ctt (credential transfer token, sent by a casting phone in setPlaylist), pairingCode + theme=cl
     * (DIAL launch payload, see iSponsorBlockTV dial_client.py), vss_host, mdx* (mdxSessionId…),
     * launch=remote (SmartTube's IntentExtractor.isRootUrl). None of these were seen in normal
     * remote navigation; whether YouTube TV puts them in the watch URL is unverified.
     */
    static String castMarkers(Map<String, String> p) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : p.entrySet()) {
            String k = e.getKey(), v = e.getValue() == null ? "" : e.getValue();
            boolean hit = k.equals("ctt") || k.equals("pairingCode") || k.equals("vss_host")
                    || k.toLowerCase(java.util.Locale.US).startsWith("mdx")
                    || (k.equals("launch") && (v.contains("remote") || v.contains("cast")));
            if (hit) { if (sb.length() > 0) sb.append(','); sb.append(k); }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new LinkedHashMap<>();
        if (q == null) return m;
        for (String part : q.split("&")) {
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String k = eq < 0 ? part : part.substring(0, eq);
            String v = eq < 0 ? "" : part.substring(eq + 1);
            try { v = java.net.URLDecoder.decode(v, "UTF-8"); } catch (Exception ignored) {}
            if (!k.isEmpty() && !m.containsKey(k)) m.put(k, v);
        }
        return m;
    }

    /** "90", "90s", "1m30s" → seconds; -1 if absent or not a time. */
    private static int parseSeconds(String t) {
        if (t == null || t.isEmpty()) return -1;
        Matcher m = Pattern.compile("(\\d+)([hms]?)").matcher(t);
        int total = 0, end = 0;
        boolean any = false;
        while (m.find()) {
            if (m.start() != end) return -1;
            end = m.end();
            any = true;
            int n;
            try { n = Integer.parseInt(m.group(1)); } catch (NumberFormatException e) { return -1; }
            String u = m.group(2);
            total += u.equals("h") ? n * 3600 : u.equals("m") ? n * 60 : n;
        }
        return any && end == t.length() ? total : -1;
    }

    @Override public String toString() {
        return videoId + (listId != null ? " list=" + listId : "") + (index >= 0 ? " index=" + index : "")
                + (startSec > 0 ? " t=" + startSec : "");
    }
}
