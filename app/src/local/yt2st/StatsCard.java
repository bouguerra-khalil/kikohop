package local.yt2st;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The stats card on KikoHop's screen: four big figures (hops today, total, ad time avoided, typical
 * speed), a 7-day bar chart of hops, and a few plain detail lines.
 */
final class StatsCard {
    private final Context c;
    private final Ui ui;
    private final TextView vToday, vTotal, vSaved, vSpeed, lSaved, lSpeed, details;
    private final WeekBars bars;

    StatsCard(Context ctx, LinearLayout parent) {
        c = ctx;
        ui = new Ui(ctx);
        LinearLayout card = vertical();
        card.setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(16));
        card.setBackground(ui.rounded(Ui.CARD, Ui.LINE, 1, 14));

        LinearLayout tiles = new LinearLayout(c);
        tiles.setOrientation(LinearLayout.HORIZONTAL);
        TextView[] t1 = tile(tiles, "HOPS TODAY");
        TextView[] t2 = tile(tiles, "ALL TIME");
        TextView[] t3 = tile(tiles, "ADS AVOIDED");
        TextView[] t4 = tile(tiles, "TYPICAL START");
        vToday = t1[0]; vTotal = t2[0]; vSaved = t3[0]; lSaved = t3[1]; vSpeed = t4[0]; lSpeed = t4[1];
        card.addView(tiles);

        TextView wk = ui.text("LAST 7 DAYS", 11, Ui.SUB, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        wk.setLetterSpacing(0.15f);
        wk.setPadding(0, ui.dp(14), 0, ui.dp(6));
        card.addView(wk);
        bars = new WeekBars(c);
        card.addView(bars, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(64)));

        details = ui.text("", 13, Ui.SUB, Typeface.create("sans-serif", Typeface.NORMAL));
        details.setLineSpacing(ui.dp(3), 1f);
        details.setPadding(0, ui.dp(12), 0, 0);
        card.addView(details);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, ui.dp(10));
        parent.addView(card, lp);
    }

    /** One figure tile: big value + small caption below; returns {value, caption}. */
    private TextView[] tile(LinearLayout row, String label) {
        LinearLayout col = vertical();
        TextView cap = ui.text(label, 10, Ui.SUB, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        cap.setLetterSpacing(0.15f);
        TextView v = ui.text("–", 26, Ui.GOLD_LIGHT, Typeface.create("serif", Typeface.BOLD));
        TextView note = ui.text("", 11, Ui.SUB, Typeface.create("sans-serif", Typeface.NORMAL));
        col.addView(cap);
        col.addView(v);
        col.addView(note);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return new TextView[]{v, note};
    }

    private LinearLayout vertical() { LinearLayout l = new LinearLayout(c); l.setOrientation(LinearLayout.VERTICAL); return l; }

    void render() {
        long total = Stats.total(c);
        vToday.setText(String.valueOf(Stats.today(c)));
        vTotal.setText(String.valueOf(total));

        vSaved.setText("≈ " + Stats.duration(Stats.secondsSavedTotal(c)));
        lSaved.setText("today ≈ " + Stats.duration(Stats.secondsSavedToday(c)));

        long[] f = HopTiming.figures(c);   // {median, best, last, slow, n}
        if (f[4] == 0) { vSpeed.setText("–"); lSpeed.setText("click → first frame"); }
        else { vSpeed.setText(HopTiming.secs(f[0])); lSpeed.setText("best " + HopTiming.secs(f[1])); }

        bars.set(Stats.week(c));

        StringBuilder d = new StringBuilder();
        if (Status.lastRedirectAt > 0 && Status.lastRedirect != null) {
            String id = Status.lastRedirect.split(" ")[0];
            ThumbCache.Meta m = ThumbCache.cachedMeta(id);
            d.append("Last hop: ").append(m != null && m.title != null ? m.title : id)
             .append("  ·  ").append(Status.ago(Status.lastRedirectAt));
        }
        if (EndOfVideo.lastAt > 0) line(d, "Video end: " + EndOfVideo.lastAction + "  ·  " + Status.ago(EndOfVideo.lastAt));
        if (f[4] > 0) {
            line(d, "Speed over the last " + f[4] + " hops: typical " + HopTiming.secs(f[0]) + ", last " + HopTiming.secs(f[2])
                    + (f[3] > 0 ? ", " + f[3] + " slow start" + (f[3] == 1 ? "" : "s") + " (SmartTube was closed)" : ""));
        }
        long checked = Stats.hopsChecked(c);
        if (AdBreaks.enabled(c) && checked > 0) {
            line(d, "YouTube announced " + Stats.adBreaksSeen(c) + " ad break" + (Stats.adBreaksSeen(c) == 1 ? "" : "s")
                    + " in " + checked + " checked video" + (checked == 1 ? "" : "s"));
        }
        line(d, "Ads avoided assumes ~" + Stats.AD_SECONDS + " s per ad break (one per hop when not checked)");
        details.setText(d.toString());
    }

    private static void line(StringBuilder d, String s) { d.append(d.length() > 0 ? "\n" : "").append(s); }

    /** Seven gold bars (today brightest) with the count above each and the weekday letter below. */
    private static final class WeekBars extends View {
        private int[] v = new int[7];
        private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG), label = new Paint(Paint.ANTI_ALIAS_FLAG),
                count = new Paint(Paint.ANTI_ALIAS_FLAG), base = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final float d;

        WeekBars(Context c) {
            super(c);
            d = c.getResources().getDisplayMetrics().density;
            label.setColor(Ui.SUB); label.setTextSize(10 * d); label.setTextAlign(Paint.Align.CENTER);
            count.setColor(Ui.GOLD_LIGHT); count.setTextSize(10 * d); count.setTextAlign(Paint.Align.CENTER);
            base.setColor(Ui.LINE); base.setStrokeWidth(d);
        }

        void set(int[] week) {
            if (!java.util.Arrays.equals(week, v)) { v = week.clone(); invalidate(); }
        }

        @Override protected void onDraw(Canvas cv) {
            int max = 1;
            for (int x : v) max = Math.max(max, x);
            float w = getWidth(), h = getHeight();
            float top = 12 * d, bottom = h - 14 * d, slot = w / 7f, bw = Math.min(slot * 0.5f, 28 * d);
            cv.drawLine(0, bottom, w, bottom, base);
            String[] days = {"S", "M", "T", "W", "T", "F", "S"};
            java.util.Calendar cal = java.util.Calendar.getInstance();
            cal.add(java.util.Calendar.DAY_OF_MONTH, -6);
            for (int i = 0; i < 7; i++) {
                float cx = slot * i + slot / 2f;
                float bh = v[i] == 0 ? 0 : Math.max(3 * d, (bottom - top) * v[i] / max);
                bar.setColor(i == 6 ? Ui.GOLD : 0x99D4AF37);
                r.set(cx - bw / 2, bottom - bh, cx + bw / 2, bottom);
                if (bh > 0) cv.drawRoundRect(r, 3 * d, 3 * d, bar);
                if (v[i] > 0) cv.drawText(String.valueOf(v[i]), cx, bottom - bh - 3 * d, count);
                label.setColor(i == 6 ? Ui.GOLD_LIGHT : Ui.SUB);
                cv.drawText(days[cal.get(java.util.Calendar.DAY_OF_WEEK) - 1], cx, h - 2 * d, label);
                cal.add(java.util.Calendar.DAY_OF_MONTH, 1);
            }
        }
    }
}
