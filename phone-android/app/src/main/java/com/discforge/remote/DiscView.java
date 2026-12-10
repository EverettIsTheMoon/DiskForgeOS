package com.discforge.remote;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/** A disc that fills from the centre outwards, one ring per track, as a real CD is written. */
final class DiscView extends View {
    static final double CAPACITY = 80 * 60;
    private static final int[] COLORS = {0xffffb454, 0xff7fd4ff, 0xffc9a6ff, 0xff6fdcb0, 0xffff9ebb, 0xffe6e07a};
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private double[] seconds = new double[0];

    DiscView(Context context) {
        super(context);
        setContentDescription("Disc space used");
    }

    void setTracks(double[] value) {
        seconds = value;
        invalidate();
    }

    private static float radius(double s) {
        double inner = 36 * 36, outer = 96 * 96;
        return (float) Math.sqrt(inner + Math.min(s, CAPACITY) / CAPACITY * (outer - inner));
    }

    private void circle(Canvas c, float r, int color) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        c.drawCircle(0, 0, r, paint);
    }

    @Override
    protected void onDraw(Canvas c) {
        float scale = Math.min(getWidth(), getHeight()) / 204f;
        c.translate(getWidth() / 2f, getHeight() / 2f);
        c.scale(scale, scale);
        circle(c, 100, 0xffc3cbe0);
        circle(c, 97, 0xff2b3453);
        double at = 0;
        paint.setStyle(Paint.Style.STROKE);
        for (int i = 0; i < seconds.length && at < CAPACITY; i++) {
            float a = radius(at), b = radius(at + Math.max(seconds[i], 4));
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(COLORS[i % COLORS.length]);
            paint.setStrokeWidth(Math.max(b - a - 0.7f, 0.5f));
            c.drawCircle(0, 0, (a + b) / 2, paint);
            at += Math.max(seconds[i], 4);
        }
        circle(c, 33, 0xffc3cbe0);
        circle(c, 22, 0xff8e99b8);
        circle(c, 11, 0xff171d30);
    }
}
