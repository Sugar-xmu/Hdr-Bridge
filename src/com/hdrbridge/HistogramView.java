package com.hdrbridge;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;

/**
 * Line-chart histogram of the composed uHDR rendering (base x gain map)
 * on Adobe's cr_encode_sRGB_Log axis (reversed from Lightroom's native
 * libLrAndroid.so): the left half carries the standard sRGB transfer
 * curve scaled by 0.51 (SDR white sits at 51% of the width), the right
 * half is a natural-log segment covering 1..16x white (4 stops) with
 * dashed markers at 2x/4x/8x white below the display capacity. Three
 * RGB curve lines share one peak normalisation, a yellow/red display
 * capacity bar runs along the bottom, with SDR/HDR tags and an optional
 * compact EXIF row.
 */
public class HistogramView extends View {

    public static final int BINS = 256;

    /**
     * Adobe cr_encode_sRGB_Log with ctor param 0.51: linear brightness v
     * (relative to SDR white) onto [0,1]. The log segment constants were
     * read from libLrAndroid.so; y(1)=0.510 and y(16)=1.000, so the two
     * segments join continuously at white.
     */
    public static float enc(float v) {
        if (!(v > 0f)) {
            return 0f;
        }
        if (v <= 0.0031308f) {
            return v * 12.92f * 0.51f;
        }
        if (v <= 1f) {
            return (1.055f * (float) Math.pow(v, 1f / 2.4f) - 0.055f) * 0.51f;
        }
        if (v <= 16f) {
            return (float) (0.15781 * Math.log(v - 0.296081) + 0.565406);
        }
        return Math.min(1f, (float) (0.009863125 * v + 0.84219));
    }

    /** Inverse of {@link #enc}: axis position (0..1) back to EV = log2(v). */
    public static float encInv(float pos) {
        if (pos <= 0f) {
            return -64f;
        }
        float v;
        if (pos <= 0.51f) {
            float s = pos / 0.51f;
            v = s <= 0.04045f ? s / 12.92f
                    : (float) Math.pow((s + 0.055f) / 1.055f, 2.4f);
        } else {
            v = (float) (Math.exp((pos - 0.565406) / 0.15781) + 0.296081);
        }
        return (float) (Math.log(v) * 1.4426950408889634);
    }

    private final int[] hr = new int[BINS];
    private final int[] hg = new int[BINS];
    private final int[] hb = new int[BINS];
    private int max = 1;
    private boolean ready;
    private float capacityEv;
    private boolean sdrOnly;   // Base mode: no HDR headroom to show
    private int axis = AXIS_EV;
    private String exif = "";

    private final Paint pBg = new Paint();
    private final Paint pR = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pG = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pB = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pFillR = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pFillG = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pFillB = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pGrid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pZero = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pAxis = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pYellow = new Paint();
    private final Paint pRed = new Paint();
    private final Paint pTag = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTagBg = new Paint();
    private final Paint pExif = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    public HistogramView(Context context) {
        super(context);
        float d = getResources().getDisplayMetrics().density;
        pBg.setColor(Color.argb(150, 18, 18, 18));
        pR.setColor(Color.argb(230, 255, 90, 90));
        pG.setColor(Color.argb(230, 110, 255, 110));
        pB.setColor(Color.argb(230, 110, 170, 255));
        for (Paint p : new Paint[]{pR, pG, pB}) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.5f * d);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeCap(Paint.Cap.ROUND);
        }
        // additive fills: R+G+B overlapping underneath all three curves
        // composites to grey, while the image stays visible through the
        // semi-transparent window
        pFillR.setColor(Color.argb(90, 255, 70, 70));
        pFillG.setColor(Color.argb(90, 70, 255, 70));
        pFillB.setColor(Color.argb(90, 70, 70, 255));
        for (Paint p : new Paint[]{pFillR, pFillG, pFillB}) {
            p.setStyle(Paint.Style.FILL);
            p.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.ADD));
        }
        pGrid.setColor(Color.parseColor("#333333"));
        pGrid.setStyle(Paint.Style.STROKE);
        pGrid.setStrokeWidth(Math.max(1f, d));
        pGrid.setPathEffect(new DashPathEffect(new float[]{4 * d, 4 * d}, 0));
        pZero.setColor(Color.parseColor("#9A9A9A"));
        pZero.setStyle(Paint.Style.STROKE);
        pZero.setStrokeWidth(1.4f * d);
        pAxis.setColor(Color.parseColor("#3A3A3A"));
        pAxis.setStyle(Paint.Style.STROKE);
        pAxis.setStrokeWidth(Math.max(1f, d));
        pYellow.setColor(Color.parseColor("#BC8901"));
        pRed.setColor(Color.parseColor("#BC0101"));
        pTag.setColor(Color.parseColor("#9A9A9A"));
        pTag.setTextSize(sp(10));
        pTag.setTextAlign(Paint.Align.CENTER);
        pTagBg.setColor(Color.argb(150, 18, 18, 18));
        pExif.setColor(Color.parseColor("#777777"));
        pExif.setTextSize(sp(9));
    }

    public void setHistogram(int[] r, int[] g, int[] b, int maxCount) {
        System.arraycopy(r, 0, hr, 0, BINS);
        System.arraycopy(g, 0, hg, 0, BINS);
        System.arraycopy(b, 0, hb, 0, BINS);
        max = Math.max(1, maxCount);
        ready = true;
        invalidate();
    }

    /** Display headroom above the SDR baseline, in EV (clamped 0..4). */
    public void setCapacity(float ev) {
        capacityEv = ev;
        invalidate();
    }

    /**
     * Base mode: hide the HDR markers and the capacity bar — the SDR
     * view has no headroom above white, so showing it would mislead.
     */
    public void setSdrOnly(boolean sdrOnly) {
        if (this.sdrOnly != sdrOnly) {
            this.sdrOnly = sdrOnly;
            invalidate();
        }
    }

    /** Adobe log axis: gamma below SDR white, log above (default). */
    public static final int AXIS_EV = 0;
    /** Uniform log2 luminance axis, in EV relative to 203 nit. */
    public static final int AXIS_LOG_NIT = 1;
    /** Window of {@link #AXIS_LOG_NIT}: 0.0124 nit .. 13000 nit. */
    public static final float LOG_LO_EV = -14f;
    public static final float LOG_HI_EV = 6f;

    /**
     * Axis flavour. An absolutely-coded base (PQ/HLG AVIF) has no SDR
     * half, so its distribution is drawn on one continuous luminance
     * axis instead of the SDR|HDR two-zone layout.
     */
    public void setAxis(int a) {
        if (axis != a) {
            axis = a;
            invalidate();
        }
    }

    /** Bin index (0..BINS-1) of an EV value on the uniform log axis. */
    public static float logBin(float ev) {
        return (ev - LOG_LO_EV) / (LOG_HI_EV - LOG_LO_EV) * BINS;
    }

    /** Compact EXIF line drawn under the capacity bar; null/empty hides it. */
    public void setExif(String s) {
        exif = s == null ? "" : s;
        invalidate();
    }

    public void clear() {
        ready = false;
        invalidate();
    }

    private static float xOf(float v, float w) {
        return enc(v) * w;
    }

    /** Display peak brightness as a multiple of SDR white. */
    private float capV() {
        return capacityEv > 0f ? (float) Math.pow(2, capacityEv) : 1f;
    }

    private float xOfEv(float ev, float w) {
        return (ev - LOG_LO_EV) / (LOG_HI_EV - LOG_LO_EV) * w;
    }

    /** Absolute luminance → EV relative to SDR white. */
    private static float evOf(float nit) {
        return (float) (Math.log(nit / 203f) / Math.log(2));
    }

    private static String nitLabel(float nit) {
        if (nit >= 1000f) {
            return (nit >= 10000f ? "10k" : "1k");
        }
        return nit >= 1f ? String.valueOf((int) nit) : "0.1";
    }

    // ---- drag-to-move + tap-to-toggle ----
    private float downRawX, downRawY, startTx, startTy, baseLeft, baseTop;
    private boolean dragging;

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float dens = getResources().getDisplayMetrics().density;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downRawX = e.getRawX();
                downRawY = e.getRawY();
                startTx = getTranslationX();
                startTy = getTranslationY();
                baseLeft = getLeft();
                baseTop = getTop();
                dragging = false;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getRawX() - downRawX;
                float dy = e.getRawY() - downRawY;
                if (!dragging
                        && (Math.abs(dx) > dens * 6f || Math.abs(dy) > dens * 6f)) {
                    dragging = true;
                }
                if (dragging && getParent() instanceof View) {
                    View p = (View) getParent();
                    float minTx = dens * 4f - baseLeft;
                    float maxTx = p.getWidth() - getWidth() - baseLeft - dens * 4f;
                    float minTy = dens * 4f - baseTop;
                    float maxTy = p.getHeight() - getHeight() - baseTop - dens * 4f;
                    setTranslationX(Math.max(minTx, Math.min(maxTx, startTx + dx)));
                    setTranslationY(Math.max(minTy, Math.min(maxTy, startTy + dy)));
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (!dragging) performClick();
                return true;
        }
        return super.onTouchEvent(e);
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        canvas.drawRect(0, 0, w, h, pBg);
        if (w < 8 || h < 8) {
            return;
        }
        float d = getResources().getDisplayMetrics().density;

        // bottom strips: capacity bar, then the EXIF row.
        // Base mode has no HDR headroom, so the capacity bar row is
        // dropped entirely and the plot gets that space back
        int exifH = exif.isEmpty() ? 0 : (int) Math.ceil(sp(13));
        int barH = sdrOnly ? 0 : (int) Math.ceil(5 * d);
        float barBottom = h - (exifH > 0 ? exifH + 2 * d : 2 * d);
        float barTop = barBottom - barH;
        float plotBottom = barTop - (sdrOnly ? 0 : 3 * d);

        if (ready && plotBottom > 12) {
            boolean logAxis = axis == AXIS_LOG_NIT;
            // dashed markers at 2x/4x/8x white (+1..+3 EV), only where
            // the display actually has that much headroom; Base mode
            // has no HDR headroom, so no markers there
            float xCap = sdrOnly ? 0f
                    : (logAxis ? xOfEv(capacityEv, w) : xOf(capV(), w));
            if (logAxis) {
                // decade gridlines: the absolute axis needs anchor
                // points in nit, not in "multiples of SDR white"
                for (int e = -1; e <= 4; e++) {
                    float nit = (float) Math.pow(10, e);
                    float x = xOfEv(evOf(nit), w);
                    if (x <= 1 || x >= w - sp(18)) {
                        continue;
                    }
                    canvas.drawLine(x, 0, x, plotBottom, pGrid);
                    canvas.drawText(nitLabel(nit), x + 2 * d, sp(10),
                            pExif);
                }
            } else {
                for (int m = 2; m <= 8; m *= 2) {
                    float x = xOf(m, w);
                    if (x < xCap) {
                        canvas.drawLine(x, 0, x, plotBottom, pGrid);
                    }
                }
                if (!sdrOnly) {
                    float x0 = xOf(1f, w);
                    canvas.drawLine(x0, 0, x0, plotBottom, pZero);
                }
            }

            // additive area fills under each curve, then the curves.
            // Base mode remaps the SDR bins across the full width —
            // no empty right half, the SDR view fills its own space
            float head = 2 * d;
            float ph = plotBottom - head;
            float xScale = (sdrOnly && !logAxis) ? w / xOf(1f, w) : 1f;
            drawFill(canvas, hr, w, plotBottom, ph, pFillR, xScale);
            drawFill(canvas, hg, w, plotBottom, ph, pFillG, xScale);
            drawFill(canvas, hb, w, plotBottom, ph, pFillB, xScale);
            drawCurve(canvas, hr, w, plotBottom, ph, pR, xScale);
            drawCurve(canvas, hg, w, plotBottom, ph, pG, xScale);
            drawCurve(canvas, hb, w, plotBottom, ph, pB, xScale);
            canvas.drawLine(0, plotBottom, w, plotBottom, pAxis);

            if (!sdrOnly && !logAxis) {
                drawTag(canvas, w * 0.25f, "SDR");
                drawTag(canvas, w * 0.75f, "HDR");
            }
        } else {
            canvas.drawText("直方图", 6 * d, 14 * d, pExif);
        }

        // display capacity bar: yellow [white, capacity], red beyond.
        // Hidden in Base mode — the SDR view has no HDR headroom.
        // On the absolute axis only the "beyond capacity" part is
        // meaningful, so just that segment is painted.
        if (!sdrOnly) {
            if (axis == AXIS_LOG_NIT) {
                float xc = xOfEv(capacityEv, w);
                if (w > xc) {
                    canvas.drawRect(xc, barTop, w, barBottom, pRed);
                }
            } else {
                float x0 = xOf(1f, w);
                float xc = xOf(capV(), w);
                if (xc > x0) {
                    canvas.drawRect(x0, barTop, xc, barBottom, pYellow);
                }
                if (w > xc) {
                    canvas.drawRect(xc, barTop, w, barBottom, pRed);
                }
            }
        }

        if (exifH > 0) {
            canvas.drawText(exif, 6 * d, h - 3 * d, pExif);
        }
    }

    private void drawCurve(Canvas c, int[] bins, float w, float base,
            float ph, Paint p, float xScale) {
        path.reset();
        for (int i = 0; i < BINS; i++) {
            float cx = (i + 0.5f) / BINS * w * xScale;
            if (cx > w) {
                break;
            }
            float t = bins[i] / (float) max;
            float cy = base - t * ph;
            if (i == 0) {
                path.moveTo(cx, cy);
            } else {
                path.lineTo(cx, cy);
            }
        }
        c.drawPath(path, p);
    }

    /** Filled area between the curve and the baseline, blended with ADD. */
    private void drawFill(Canvas c, int[] bins, float w, float base,
            float ph, Paint p, float xScale) {
        path.reset();
        path.moveTo(0, base);
        for (int i = 0; i < BINS; i++) {
            float cx = (i + 0.5f) / BINS * w * xScale;
            if (cx > w) {
                break;
            }
            float t = bins[i] / (float) max;
            path.lineTo(cx, base - t * ph);
        }
        path.lineTo(Math.min(w * xScale, w), base);
        path.close();
        c.drawPath(path, p);
    }

    private void drawTag(Canvas c, float cx, String text) {
        float tw = pTag.measureText(text);
        c.drawRect(cx - tw / 2 - 4, 3, cx + tw / 2 + 4, sp(15), pTagBg);
        c.drawText(text, cx, sp(13), pTag);
    }

    private float sp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v,
                getResources().getDisplayMetrics());
    }
}
