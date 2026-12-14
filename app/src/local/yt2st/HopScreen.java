package local.yt2st;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.TransitionDrawable;
import android.os.Build;
import android.os.Handler;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Builds the hopping screen ("cover") that RedirectService shows while it switches to SmartTube.
 *
 * Classic: the KH logo inside the animated gold LoadingRing, "KikoHop", "Opening in SmartTube…".
 * Video ("Show video on hopping screen", default on, needs a video ID): the selected video's thumbnail
 * on a rounded card wrapped by a gold comet border (FrameRing), its blurred thumbnail as a dimmed
 * full-screen backdrop with a vignette, the title in serif gold and the channel below it.
 * The screen appears at once with the KH logo on the card; thumbnail and title fade in when
 * ThumbCache delivers them (never waits for the network).
 */
final class HopScreen implements ThumbCache.Listener {
    private static final int GOLD_LIGHT = 0xFFF3E2A9, MUTED = 0xFF9C978C, CHANNEL = 0xFFC4A95F;
    private static final int CARD_BG = 0xFF0B0B0B;
    private static final float BACKDROP_ALPHA = 0.32f;

    private final Context c;
    private final Handler main;
    private final float d;
    private final int sw, sh;

    // classic
    private FrameLayout classic;
    private LoadingRing ring;

    // video
    private FrameLayout video;
    private FrameRing frameRing;
    private ImageView backdrop, thumb, cardLogo;
    private TextView title, channel;
    private Bitmap thumbShown;

    private View current;
    private String boundId;   // video whose data may still arrive (null: ignore late results)

    HopScreen(Context c, Handler main) {
        this.c = c;
        this.main = main;
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        d = dm.density;
        sw = Math.max(dm.widthPixels, dm.heightPixels);
        sh = Math.min(dm.widthPixels, dm.heightPixels);
    }

    /** The view to show for this hop ({@code videoId} may be null: classic screen). */
    View prepare(String videoId) {
        if (videoId == null || !Status.coverShowVideo(c)) {
            boundId = null;
            if (classic == null) classic = buildClassic();
            current = classic;
        } else {
            if (video == null) video = buildVideo();
            bind(videoId);
            current = video;
        }
        return current;
    }

    /** While shown: another video was selected; show that one instead (video screen only). */
    void update(String videoId) {
        if (current == video && video != null && videoId != null && !videoId.equals(boundId)) bind(videoId);
    }

    void start() {
        if (current == classic && ring != null) ring.start();
        if (current == video && frameRing != null) frameRing.start();
    }

    void stop() {
        if (ring != null) ring.stop();
        if (frameRing != null) frameRing.stop();
        boundId = null;
    }

    // ---------------- data ----------------

    private void bind(String id) {
        boundId = id;
        thumb.animate().cancel();
        backdrop.animate().cancel();
        cardLogo.animate().cancel();
        title.animate().cancel();
        channel.animate().cancel();

        ThumbCache.Thumb t = ThumbCache.cachedThumb(id);
        if (t != null) {
            showThumb(t, false);
        } else {
            thumbShown = null;
            thumb.setImageDrawable(null);
            thumb.setAlpha(0f);
            backdrop.setImageDrawable(null);
            backdrop.setAlpha(0f);
            cardLogo.setAlpha(1f);
        }
        ThumbCache.Meta m = ThumbCache.cachedMeta(id);
        if (m != null) {
            showMeta(m, false);
        } else {
            title.setText("");
            channel.setText("");
            title.setAlpha(0f);
            channel.setAlpha(0f);
        }
        ThumbCache.load(id, main, this);   // only what is not cached yet
    }

    @Override public void onThumb(String id, ThumbCache.Thumb t) {
        if (id.equals(boundId)) showThumb(t, true);
    }

    @Override public void onMeta(String id, ThumbCache.Meta m) {
        if (id.equals(boundId)) showMeta(m, true);
    }

    private void showThumb(ThumbCache.Thumb t, boolean animate) {
        BitmapDrawable next = new BitmapDrawable(c.getResources(), t.card);
        if (animate && thumbShown != null && thumb.getDrawable() != null) {
            // sharper image (maxres) replacing the first one: cross-fade on the card
            TransitionDrawable td = new TransitionDrawable(new Drawable[]{
                    new BitmapDrawable(c.getResources(), thumbShown), next});
            td.setCrossFadeEnabled(true);
            thumb.setImageDrawable(td);
            td.startTransition(350);
        } else {
            thumb.setImageDrawable(next);
        }
        thumbShown = t.card;
        BitmapDrawable bd = new BitmapDrawable(c.getResources(), t.backdrop);
        bd.setFilterBitmap(true);
        backdrop.setImageDrawable(bd);
        if (animate) {
            thumb.animate().alpha(1f).setDuration(420).start();
            cardLogo.animate().alpha(0f).setDuration(420).start();
            backdrop.animate().alpha(BACKDROP_ALPHA).setDuration(800).start();
        } else {
            thumb.setAlpha(1f);
            cardLogo.setAlpha(0f);
            backdrop.setAlpha(BACKDROP_ALPHA);
        }
    }

    private void showMeta(ThumbCache.Meta m, boolean animate) {
        title.setText(m.title);
        channel.setText(m.author);
        if (animate) {
            float dy = 6 * d;
            title.setTranslationY(dy);
            channel.setTranslationY(dy);
            title.animate().alpha(1f).translationY(0f).setDuration(380).start();
            channel.animate().alpha(1f).translationY(0f).setStartDelay(90).setDuration(380).start();
        } else {
            title.setAlpha(1f);
            channel.setAlpha(1f);
            title.setTranslationY(0f);
            channel.setTranslationY(0f);
        }
    }

    // ---------------- views ----------------

    private static GradientDrawable background() {
        return new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF17130C, 0xFF0B0B0D, 0xFF0B0B0D});
    }

    private TextView text(String s, float sp, int color, Typeface tf, float spacing) {
        TextView tv = new TextView(c);
        tv.setText(s);
        tv.setTextColor(color);
        tv.setTextSize(sp);
        tv.setTypeface(tf);
        tv.setLetterSpacing(spacing);
        tv.setGravity(Gravity.CENTER);
        tv.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
        tv.setIncludeFontPadding(false);
        return tv;
    }

    private static final ViewOutlineProvider OVAL = new ViewOutlineProvider() {
        @Override public void getOutline(View v, Outline o) { o.setOval(0, 0, v.getWidth(), v.getHeight()); }
    };

    /** The original hopping screen (unchanged look). */
    private FrameLayout buildClassic() {
        FrameLayout root = new FrameLayout(c);
        root.setBackground(background());
        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        // logo inside an animated gold loading ring
        FrameLayout ringBox = new FrameLayout(c);
        ring = new LoadingRing(c);
        ringBox.addView(ring, new FrameLayout.LayoutParams((int) (196 * d), (int) (196 * d), Gravity.CENTER));
        ImageView logo = new ImageView(c);
        logo.setImageResource(R.drawable.kikohop_icon);
        ringBox.addView(logo, new FrameLayout.LayoutParams((int) (128 * d), (int) (128 * d), Gravity.CENTER));
        col.addView(ringBox, new LinearLayout.LayoutParams((int) (196 * d), (int) (196 * d)));
        TextView name = new TextView(c);
        name.setText("KikoHop");
        name.setTextColor(GOLD_LIGHT);
        name.setTextSize(30);
        name.setLetterSpacing(0.04f);
        name.setGravity(Gravity.CENTER);
        name.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
        name.setTypeface(Typeface.create("serif", Typeface.BOLD));
        name.setPadding(0, (int) (18 * d), 0, (int) (4 * d));
        col.addView(name, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        TextView tv = new TextView(c);
        tv.setText("Opening in SmartTube…");
        tv.setTextColor(MUTED);
        tv.setTextSize(15);
        tv.setLetterSpacing(0.08f);
        tv.setGravity(Gravity.CENTER);
        tv.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
        col.addView(tv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(col, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        return root;
    }

    /** Thumbnail card + gold comet border, title, channel, status — centred inside the 5% safe area. */
    private FrameLayout buildVideo() {
        FrameLayout root = new FrameLayout(c);
        root.setBackground(background());

        // full-bleed blurred backdrop (tiny pre-blurred bitmap; RenderEffect smooths the upscale on 31+)
        backdrop = new ImageView(c);
        backdrop.setScaleType(ImageView.ScaleType.CENTER_CROP);
        backdrop.setAlpha(0f);
        if (Build.VERSION.SDK_INT >= 31) {
            float r = 28 * d;
            backdrop.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP));
        }
        root.addView(backdrop, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(new Vignette(c), new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        // texts first: their line heights decide how big the card can be
        int textW = Math.round(sw * 0.62f);
        title = text("", 22, GOLD_LIGHT, Typeface.create("serif", Typeface.NORMAL), 0.01f);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setLineSpacing(3 * d, 1f);
        title.setShadowLayer(10 * d, 0, 2 * d, 0xB0000000);
        channel = text("", 12.5f, CHANNEL, Typeface.create("sans-serif-medium", Typeface.NORMAL), 0.16f);
        channel.setAllCaps(true);
        channel.setSingleLine(true);
        channel.setEllipsize(TextUtils.TruncateAt.END);
        channel.setShadowLayer(8 * d, 0, 1 * d, 0xB0000000);
        TextView status = text("Opening in SmartTube…", 13, MUTED,
                Typeface.create("sans-serif", Typeface.NORMAL), 0.08f);

        int gapTitle = Math.round(8 * d), gapChannel = Math.round(8 * d), gapStatus = Math.round(18 * d);
        int metaH = 2 * title.getLineHeight() + Math.round(3 * d) + gapChannel + channel.getLineHeight();
        int statusH = Math.round(22 * d);

        // card size: ~42% of the screen width, smaller if the column would not fit 90% of the height
        float radius = 14 * d;
        frameRing = new FrameRing(c, radius);
        int pad = frameRing.pad;
        int cardW = Math.round(sw * 0.42f);
        int maxCardH = Math.round(sh * 0.90f) - 2 * pad - gapTitle - metaH - gapStatus - statusH;
        int cardH = Math.min(Math.round(cardW * 9f / 16f), maxCardH);
        cardW = Math.round(cardH * 16f / 9f);

        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);

        // card wrapped by the gold comet border
        FrameLayout stage = new FrameLayout(c);
        stage.addView(frameRing, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        FrameLayout card = new FrameLayout(c);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(CARD_BG);
        cardBg.setCornerRadius(radius);
        card.setBackground(cardBg);
        card.setClipToOutline(true);
        cardLogo = new ImageView(c);
        cardLogo.setImageResource(R.drawable.kikohop_icon);
        cardLogo.setOutlineProvider(OVAL);
        cardLogo.setClipToOutline(true);
        int logo = Math.round(cardH * 0.5f);
        card.addView(cardLogo, new FrameLayout.LayoutParams(logo, logo, Gravity.CENTER));
        thumb = new ImageView(c);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setAlpha(0f);
        card.addView(thumb, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(cardW, cardH, Gravity.CENTER);
        stage.addView(card, cardLp);
        col.addView(stage, new LinearLayout.LayoutParams(cardW + 2 * pad, cardH + 2 * pad));

        // title (max 2 lines) + channel, centred together in a fixed-height box (no jump when they arrive)
        LinearLayout meta = new LinearLayout(c);
        meta.setOrientation(LinearLayout.VERTICAL);
        meta.setGravity(Gravity.CENTER);
        meta.addView(title, new LinearLayout.LayoutParams(textW, LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(textW, LinearLayout.LayoutParams.WRAP_CONTENT);
        chLp.topMargin = gapChannel;
        meta.addView(channel, chLp);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(textW, metaH);
        metaLp.topMargin = gapTitle;
        col.addView(meta, metaLp);

        // small round KH logo + "Opening in SmartTube…"
        LinearLayout statusRow = new LinearLayout(c);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER);
        ImageView mini = new ImageView(c);
        mini.setImageResource(R.drawable.kikohop_icon);
        mini.setOutlineProvider(OVAL);
        mini.setClipToOutline(true);
        statusRow.addView(mini, new LinearLayout.LayoutParams(statusH, statusH));
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stLp.leftMargin = Math.round(10 * d);
        statusRow.addView(status, stLp);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(textW, statusH);
        rowLp.topMargin = gapStatus;
        col.addView(statusRow, rowLp);

        FrameLayout.LayoutParams colLp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        int mx = Math.round(sw * 0.05f), my = Math.round(sh * 0.05f);   // TV overscan safe area
        colLp.setMargins(mx, my, mx, my);
        root.addView(col, colLp);
        return root;
    }

    /** Darkens the edges (warm black) so the centre and the text stand out over the backdrop. */
    private static final class Vignette extends View {
        private final Paint p = new Paint();

        Vignette(Context c) { super(c); }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            float r = (float) Math.hypot(w, h) / 2f;
            p.setShader(new RadialGradient(w / 2f, h / 2f, r,
                    new int[]{0x00000000, 0x14080604, 0x99080604, 0xE6080604},
                    new float[]{0f, 0.35f, 0.75f, 1f}, Shader.TileMode.CLAMP));
        }

        @Override protected void onDraw(Canvas canvas) {
            canvas.drawRect(0, 0, getWidth(), getHeight(), p);
        }
    }
}
