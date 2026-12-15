package local.yt2st;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Calendar;

/**
 * Persisted hop counters for the status screen: hops today (resets at local midnight), hops in total,
 * and "ads skipped (est.)". The estimate simply equals the hop count: every hop avoids YouTube's own
 * player, which may or may not have shown an ad, so it is an upper-bound guess, not a measurement.
 * With "Count YouTube ad breaks" on, it also keeps the ad breaks YouTube announced for hopped videos
 * (AdBreaks.java) and how many hops were checked; unchecked hops keep the estimate.
 */
final class Stats {

    private static final String DAY = "statsDay", TODAY = "statsToday", TOTAL = "statsTotal";

    /** Called once per successful hop. */
    static synchronized void recordHop(Context c) {
        SharedPreferences p = Status.prefs(c);
        int day = localDay();
        int today = p.getInt(DAY, 0) == day ? p.getInt(TODAY, 0) : 0;
        p.edit().putInt(DAY, day).putInt(TODAY, today + 1).putLong(TOTAL, p.getLong(TOTAL, 0) + 1)
                .putString("lastHopId", Status.lastRedirect == null ? null : Status.lastRedirect.split(" ")[0])
                .putLong("lastHopAt", System.currentTimeMillis()).remove("lastHopTitle")
                .putString(WEEK, bumpWeek(p.getString(WEEK, ""), day)).apply();
    }

    // ---- last 7 days (for the bar chart): "yyyymmdd:n;..." ----
    private static final String WEEK = "statsWeek";

    private static String bumpWeek(String s, int day) {
        java.util.LinkedHashMap<Integer, Integer> m = parseWeek(s);
        m.put(day, (m.containsKey(day) ? m.get(day) : 0) + 1);
        StringBuilder sb = new StringBuilder();
        int[] keep = lastDays(7);
        for (int d : keep) if (m.containsKey(d)) sb.append(sb.length() > 0 ? ";" : "").append(d).append(':').append(m.get(d));
        return sb.toString();
    }

    private static java.util.LinkedHashMap<Integer, Integer> parseWeek(String s) {
        java.util.LinkedHashMap<Integer, Integer> m = new java.util.LinkedHashMap<>();
        for (String e : s.split(";")) {
            int i = e.indexOf(':');
            if (i <= 0) continue;
            try { m.put(Integer.parseInt(e.substring(0, i)), Integer.parseInt(e.substring(i + 1))); } catch (NumberFormatException ignored) {}
        }
        return m;
    }

    /** yyyymmdd of the last n days, oldest first (today last). */
    static int[] lastDays(int n) {
        int[] r = new int[n];
        Calendar cal = Calendar.getInstance();
        for (int i = n - 1; i >= 0; i--) {
            r[i] = cal.get(Calendar.YEAR) * 10000 + (cal.get(Calendar.MONTH) + 1) * 100 + cal.get(Calendar.DAY_OF_MONTH);
            cal.add(Calendar.DAY_OF_MONTH, -1);
        }
        return r;
    }

    /** Hops per day for the last 7 days, oldest first. Days before this feature count as 0 (today uses the live counter). */
    static int[] week(Context c) {
        java.util.LinkedHashMap<Integer, Integer> m = parseWeek(Status.prefs(c).getString(WEEK, ""));
        int[] days = lastDays(7), r = new int[7];
        // Backfill: the per-day counter from before the chart existed still holds its last day's hops.
        SharedPreferences p = Status.prefs(c);
        int lastDay = p.getInt(DAY, 0);
        if (lastDay != 0 && !m.containsKey(lastDay)) m.put(lastDay, p.getInt(TODAY, 0));
        for (int i = 0; i < 7; i++) r[i] = m.containsKey(days[i]) ? m.get(days[i]) : 0;
        r[6] = Math.max(r[6], today(c));
        return r;
    }

    // ---- time saved: the user sees ~60 s of ads per ad break in the official app ----
    static final int AD_SECONDS = 60;

    /**
     * Estimated ad time avoided, in seconds: checked hops count 60 s per announced ad break; hops that were
     * not checked (ad counting off, offline, older hops) count one 60 s break each.
     */
    static long secondsSavedTotal(Context c) {
        SharedPreferences p = Status.prefs(c);
        long unchecked = Math.max(0, total(c) - p.getLong(CHK_TOTAL, 0));
        return (p.getLong(AD_TOTAL, 0) + unchecked) * AD_SECONDS;
    }

    static long secondsSavedToday(Context c) {
        SharedPreferences p = Status.prefs(c);
        boolean same = p.getInt(AD_DAY, 0) == localDay();
        long breaks = same ? p.getInt(AD_TODAY, 0) : 0, checked = same ? p.getInt(CHK_TODAY, 0) : 0;
        return (breaks + Math.max(0, today(c) - checked)) * AD_SECONDS;
    }

    /** Ad breaks YouTube announced for checked hops, and how many hops were checked (all time). */
    static long adBreaksSeen(Context c) { return Status.prefs(c).getLong(AD_TOTAL, 0); }
    static long hopsChecked(Context c) { return Status.prefs(c).getLong(CHK_TOTAL, 0); }

    /** "1 h 05 min", "12 min", "45 s". */
    static String duration(long sec) {
        if (sec >= 3600) return (sec / 3600) + " h " + String.format(java.util.Locale.US, "%02d", sec / 60 % 60) + " min";
        if (sec >= 60) return (sec / 60) + " min";
        return sec == 0 ? "0 min" : "<1 min";
    }

    static int today(Context c) {
        SharedPreferences p = Status.prefs(c);
        return p.getInt(DAY, 0) == localDay() ? p.getInt(TODAY, 0) : 0;
    }

    static long total(Context c) { return Status.prefs(c).getLong(TOTAL, 0); }

    /** Estimate: one possible ad avoided per hop. */
    static long adsSkippedEstimate(Context c) { return total(c); }

    /**
     * "Today 4  ·  Total 57  ·  Ads skipped ≈57 (est., 1 per hop)", or with "Count YouTube ad breaks" on:
     * "Today 4  ·  Total 57\nAd breaks skipped: today 3  ·  total 12  ·  ≈+45 hops not checked".
     */
    static String summary(Context c) {
        String s = "Today " + today(c) + "  ·  Total " + total(c);
        if (!AdBreaks.enabled(c)) return s + "  ·  Ads skipped ≈" + adsSkippedEstimate(c) + " (est., 1 per hop)";
        SharedPreferences p = Status.prefs(c);
        boolean sameDay = p.getInt(AD_DAY, 0) == localDay();
        s += "\nAd breaks skipped: today " + (sameDay ? p.getInt(AD_TODAY, 0) : 0) + "  ·  total " + p.getLong(AD_TOTAL, 0);
        long unchecked = total(c) - p.getLong(CHK_TOTAL, 0);
        if (unchecked > 0) s += "  ·  ≈+" + unchecked + " hop" + (unchecked == 1 ? "" : "s") + " not checked";
        return s;
    }

    // ---- ad breaks (AdBreaks.java): YouTube-announced breaks of hopped videos, and how many hops were checked ----
    private static final String AD_DAY = "adDay", AD_TODAY = "adToday", AD_TOTAL = "adTotal",
            CHK_TODAY = "adCheckedToday", CHK_TOTAL = "adCheckedTotal";

    /** One checked hop whose video announced {@code breaks} ad breaks (any thread). */
    static synchronized void recordAdBreaks(Context c, int breaks) {
        SharedPreferences p = Status.prefs(c);
        int day = localDay();
        boolean same = p.getInt(AD_DAY, 0) == day;
        p.edit().putInt(AD_DAY, day)
                .putInt(AD_TODAY, (same ? p.getInt(AD_TODAY, 0) : 0) + breaks)
                .putInt(CHK_TODAY, (same ? p.getInt(CHK_TODAY, 0) : 0) + 1)
                .putLong(AD_TOTAL, p.getLong(AD_TOTAL, 0) + breaks)
                .putLong(CHK_TOTAL, p.getLong(CHK_TOTAL, 0) + 1)
                .apply();
    }
    // ---- end ad breaks ----

    /** yyyymmdd in the device's time zone, so "today" rolls over at local midnight. */
    static int localDay() {
        Calendar cal = Calendar.getInstance();
        return cal.get(Calendar.YEAR) * 10000 + (cal.get(Calendar.MONTH) + 1) * 100 + cal.get(Calendar.DAY_OF_MONTH);
    }

    private Stats() {}
}
