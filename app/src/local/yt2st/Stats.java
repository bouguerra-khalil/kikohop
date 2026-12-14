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
        p.edit().putInt(DAY, day).putInt(TODAY, today + 1).putLong(TOTAL, p.getLong(TOTAL, 0) + 1).apply();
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
