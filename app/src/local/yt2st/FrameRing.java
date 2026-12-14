package local.yt2st;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RectF;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * LoadingRing's rounded-rectangle sibling: wraps the video card on the hopping screen (HopScreen)
 * with a faint gold track, a comet that runs around the card at constant speed (fading tail, bright
 * head) and the same soft breathing glow. The card sits {@link #pad} inside this view's edges.
 */
final class FrameRing extends View {
    private static final int GOLD = 0xFFD4AF37, GOLD_LIGHT = 0xFFF3E2A9;
    private static final int SEGMENTS = 28;
    private static final float COMET = 0.32f;   // tail length, fraction of the perimeter

    final int pad;                 // distance from this view's edge to the card
    private final float gap, cardRadius, stroke;
    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trail = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint head = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path frame = new Path(), seg = new Path();
    private final PathMeasure pm = new PathMeasure();
    private final RectF box = new RectF();
    private final float[] pos = new float[2];
    private float len, phase, breath;
    private ValueAnimator spin, pulse;

    FrameRing(Context c, float cardRadiusPx) {
        super(c);
        float d = c.getResources().getDisplayMetrics().density;
        pad = Math.round(16 * d);
        gap = 7 * d;
        cardRadius = cardRadiusPx;
        stroke = 3.5f * d;
        track.setStyle(Paint.Style.STROKE);
        track.setStrokeWidth(1.5f * d);
        track.setColor(0x33D4AF37);
        arc.setStyle(Paint.Style.STROKE);
        arc.setStrokeWidth(stroke);
        arc.setStrokeCap(Paint.Cap.BUTT);
        trail.setStyle(Paint.Style.STROKE);
        trail.setStrokeWidth(9 * d);
        trail.setStrokeCap(Paint.Cap.BUTT);
        head.setStyle(Paint.Style.FILL);
        glow.setStyle(Paint.Style.STROKE);
        glow.setStrokeWidth(10 * d);
    }

    void start() {
        stop();
        spin = ValueAnimator.ofFloat(0f, 1f);
        spin.setDuration(2400);
        spin.setRepeatCount(ValueAnimator.INFINITE);
        spin.setInterpolator(new LinearInterpolator());
        spin.addUpdateListener(a -> { phase = (float) a.getAnimatedValue(); invalidate(); });
        spin.start();
        pulse = ValueAnimator.ofFloat(0f, 1f);
        pulse.setDuration(1400);
        pulse.setRepeatCount(ValueAnimator.INFINITE);
        pulse.setRepeatMode(ValueAnimator.REVERSE);
        pulse.addUpdateListener(a -> breath = (float) a.getAnimatedValue());
        pulse.start();
    }

    void stop() {
        if (spin != null) spin.cancel();
        if (pulse != null) pulse.cancel();
        spin = pulse = null;
    }

    @Override protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        float in = pad - gap;
        box.set(in, in, w - in, h - in);
        frame.reset();
        float r = cardRadius + gap;
        frame.addRoundRect(box, r, r, Path.Direction.CW);
        pm.setPath(frame, true);
        len = pm.getLength();
    }

    @Override protected void onDraw(Canvas c) {
        if (len <= 0) return;
        // soft breathing glow + faint full track
        glow.setColor(Color.argb((int) (14 + 26 * breath), 212, 175, 55));
        c.drawPath(frame, glow);
        c.drawPath(frame, track);

        // comet: SEGMENTS pieces from the head backwards, fading out and shifting light gold -> gold
        float headAt = phase * len, piece = COMET * len / SEGMENTS;
        for (int i = SEGMENTS - 1; i >= 0; i--) {
            float f = 1f - (float) i / SEGMENTS;                    // 1 at the head, ~0 at the tail end
            float a = (float) Math.pow(f, 1.7);
            segment(headAt - piece * (i + 1), headAt - piece * i + (i == 0 ? 0 : 0.5f));
            if (i < SEGMENTS / 2) {
                trail.setColor(Color.argb((int) (40 * a), 212, 175, 55));
                c.drawPath(seg, trail);
            }
            arc.setColor(blend(GOLD, GOLD_LIGHT, f * f, (int) (255 * a)));
            c.drawPath(seg, arc);
        }
        // bright head with a small halo
        pm.getPosTan(headAt, pos, null);
        head.setColor(0x40F3E2A9);
        c.drawCircle(pos[0], pos[1], stroke * 2.2f, head);
        head.setColor(GOLD_LIGHT);
        c.drawCircle(pos[0], pos[1], stroke * 0.95f, head);
    }

    /** seg = part of the frame between two distances along it (wrapping around the start). */
    private void segment(float from, float to) {
        seg.reset();
        from = wrap(from);
        to = wrap(to);
        if (from <= to) {
            pm.getSegment(from, to, seg, true);
        } else {
            pm.getSegment(from, len, seg, true);
            pm.getSegment(0, to, seg, true);
        }
    }

    private float wrap(float d) {
        d %= len;
        return d < 0 ? d + len : d;
    }

    private static int blend(int c0, int c1, float t, int alpha) {
        int r = (int) (Color.red(c0) + (Color.red(c1) - Color.red(c0)) * t);
        int g = (int) (Color.green(c0) + (Color.green(c1) - Color.green(c0)) * t);
        int b = (int) (Color.blue(c0) + (Color.blue(c1) - Color.blue(c0)) * t);
        return Color.argb(alpha, r, g, b);
    }
}
