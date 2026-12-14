package local.yt2st;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Calendar;

/**
 * Persisted hop counters for the status screen: hops today (resets at local midnight), hops in total,
 * and "ads skipped (est.)". The estimate simply equals the hop count: every hop avoids YouTube's own
 * player, which may or may not have shown an ad, so it is an upper-bound guess, not a measurement.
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

    /** e.g. "Today 4  ·  Total 57  ·  Ads skipped ≈57 (est.)" */
    static String summary(Context c) {
        return "Today " + today(c) + "  ·  Total " + total(c) + "  ·  Ads skipped ≈" + adsSkippedEstimate(c) + " (est.)";
    }

    /** yyyymmdd in the device's time zone, so "today" rolls over at local midnight. */
    private static int localDay() {
        Calendar cal = Calendar.getInstance();
        return cal.get(Calendar.YEAR) * 10000 + (cal.get(Calendar.MONTH) + 1) * 100 + cal.get(Calendar.DAY_OF_MONTH);
    }

    private Stats() {}
}
