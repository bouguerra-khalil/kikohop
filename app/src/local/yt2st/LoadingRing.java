package local.yt2st;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SweepGradient;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * Gold loading ring drawn around the KikoHop logo on the hopping screen:
 * a faint full track, a rotating comet-style arc with a bright head, and a soft breathing glow.
 */
final class LoadingRing extends View {
    private static final int GOLD = 0xFFD4AF37, GOLD_LIGHT = 0xFFF3E2A9;

    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint head = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private final float stroke;
    private float angle, breath;
    private ValueAnimator spin, pulse;

    LoadingRing(Context c) {
        super(c);
        float d = c.getResources().getDisplayMetrics().density;
        stroke = 4 * d;
        track.setStyle(Paint.Style.STROKE);
        track.setStrokeWidth(1.5f * d);
        track.setColor(0x33D4AF37);
        arc.setStyle(Paint.Style.STROKE);
        arc.setStrokeWidth(stroke);
        arc.setStrokeCap(Paint.Cap.ROUND);
        head.setStyle(Paint.Style.FILL);
        head.setColor(GOLD_LIGHT);
        glow.setStyle(Paint.Style.STROKE);
        glow.setStrokeWidth(10 * d);
        setLayerType(LAYER_TYPE_HARDWARE, null);
    }

    void start() {
        stop();
        spin = ValueAnimator.ofFloat(0f, 360f);
        spin.setDuration(1100);
        spin.setRepeatCount(ValueAnimator.INFINITE);
        spin.setInterpolator(new LinearInterpolator());
        spin.addUpdateListener(a -> { angle = (float) a.getAnimatedValue(); invalidate(); });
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

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        float pad = glow.getStrokeWidth();
        box.set(pad, pad, w - pad, h - pad);
        float cx = w / 2f, cy = h / 2f, r = box.width() / 2f;

        // soft breathing glow
        glow.setColor(Color.argb((int) (18 + 30 * breath), 212, 175, 55));
        c.drawCircle(cx, cy, r, glow);
        // faint full track
        c.drawCircle(cx, cy, r, track);

        // rotating comet arc: transparent tail -> gold -> light head
        c.save();
        c.rotate(angle, cx, cy);
        arc.setShader(new SweepGradient(cx, cy,
                new int[]{0x00D4AF37, 0x00D4AF37, GOLD, GOLD_LIGHT},
                new float[]{0f, 0.45f, 0.85f, 1f}));
        c.drawArc(box, 0f, 300f, false, arc);
        // bright head dot at the leading end (300°)
        double a = Math.toRadians(300);
        c.drawCircle(cx + (float) (r * Math.cos(a)), cy + (float) (r * Math.sin(a)), stroke * 0.9f, head);
        c.restore();
    }
}
