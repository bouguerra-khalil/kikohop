package local.yt2st;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * KikoHop's gold/black look, shared by the control screen (MainActivity) and the setup wizard
 * (SetupActivity): palette, drawables, text, layout helpers and the common rows/pills.
 */
final class Ui {
    // ---- palette ----
    static final int BG = 0xFF0B0B0D, CARD = 0xFF16161A, CARD_FOCUS = 0xFF241F15, LINE = 0xFF2B2720;
    static final int GOLD = 0xFFD4AF37, GOLD_LIGHT = 0xFFF3E2A9, TEXT = 0xFFEDEAE3, SUB = 0xFF9C978C;
    static final int GREEN = 0xFF4CD07D, AMBER = 0xFFE8B04B, RED = 0xFFE5534B;

    private final Context c;

    Ui(Context c) { this.c = c; }

    int dp(int v) { return (int) (v * c.getResources().getDisplayMetrics().density); }

    GradientDrawable rounded(int fill, int stroke, int strokeDp, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) g.setStroke(dp(strokeDp), stroke);
        return g;
    }

    /** Normal: dark card + hairline. Focused: warm card + 2dp gold border (clearly visible from the sofa). */
    Drawable focusable(int normal, int focused, int radiusDp) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, rounded(focused, GOLD, 2, radiusDp));
        s.addState(new int[]{android.R.attr.state_pressed}, rounded(focused, GOLD, 2, radiusDp));
        s.addState(new int[]{}, rounded(normal, LINE, 1, radiusDp));
        return s;
    }

    GradientDrawable dot(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        return g;
    }

    TextView text(String t, int sp, int color, Typeface tf) {
        TextView v = new TextView(c);
        v.setText(t);
        v.setTextSize(sp);
        v.setTextColor(color);
        v.setTypeface(tf);
        return v;
    }

    LinearLayout vertical() { LinearLayout l = new LinearLayout(c); l.setOrientation(LinearLayout.VERTICAL); return l; }
    LinearLayout horizontal() { LinearLayout l = new LinearLayout(c); l.setOrientation(LinearLayout.HORIZONTAL); return l; }

    LinearLayout.LayoutParams lp(int w, int hgt, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, hgt);
        p.setMargins(l, t, r, b);
        return p;
    }

    /** Rounded focusable pill button. */
    TextView pill(String label, Runnable action) {
        TextView t = text(label, 14, GOLD_LIGHT, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(18), dp(8), dp(18), dp(8));
        t.setFocusable(true);
        t.setClickable(true);
        t.setBackground(focusable(0xFF1F1C16, CARD_FOCUS, 40));
        t.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.setMargins(dp(8), 0, 0, 0);
        t.setLayoutParams(p);
        return t;
    }

    /** Small gold upper-case section title. */
    TextView section(String label) {
        TextView t = text(label, 12, GOLD, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setLetterSpacing(0.25f);
        t.setPadding(dp(4), dp(14), 0, dp(10));
        return t;
    }

    View goldRule() {
        View v = new View(c);
        v.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0x00D4AF37, GOLD, 0x00D4AF37}));
        return v;
    }

    /** Focusable action row (title, gold value, "›") added to parent; returns the value label. */
    TextView actionRow(LinearLayout parent, String title, String value, Runnable action) {
        LinearLayout row = horizontal();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        row.setFocusable(true);
        row.setClickable(true);
        row.setBackground(focusable(CARD, CARD_FOCUS, 14));
        row.addView(text(title, 15, TEXT, Typeface.create("sans-serif-medium", Typeface.NORMAL)),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView val = text(value, 13, GOLD, Typeface.create("sans-serif", Typeface.NORMAL));
        row.addView(val);
        row.addView(text("  ›", 18, GOLD, Typeface.DEFAULT));
        row.setOnClickListener(v -> action.run());
        parent.addView(row, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0, 0, 0, dp(8)));
        return val;
    }

    /** KikoHop logo + title + subtitle; returns the header row (callers may append views on the right). */
    LinearLayout header(String title, String subtitle) {
        LinearLayout header = horizontal();
        header.setGravity(Gravity.CENTER_VERTICAL);
        android.widget.ImageView logo = new android.widget.ImageView(c);
        logo.setImageResource(R.drawable.kikohop_icon);
        header.addView(logo, new LinearLayout.LayoutParams(dp(64), dp(64)));
        LinearLayout titles = vertical();
        titles.setPadding(dp(18), 0, 0, 0);
        TextView t = text(title, 34, GOLD_LIGHT, Typeface.create("serif", Typeface.BOLD));
        t.setLetterSpacing(0.04f);
        titles.addView(t);
        titles.addView(text(subtitle, 15, SUB, Typeface.create("sans-serif-light", Typeface.NORMAL)));
        header.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return header;
    }
}
