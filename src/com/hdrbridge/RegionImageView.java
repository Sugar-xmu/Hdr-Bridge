package com.hdrbridge;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Canvas;
import android.graphics.Gainmap;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.widget.ImageView;

/**
 * ImageView that renders a huge photo through BitmapRegionDecoder: only
 * the visible rectangle (plus a margin) is ever decoded, so arbitrary
 * size images load without OOM and stay sharp at every zoom level.
 *
 * EXIF orientation is folded into a raw->upright matrix applied between
 * the ImageView matrix (fit-center / zoom / pan, computed by ZoomHandler
 * against the upright display dimensions) and the decoded raw pixels.
 * The region we decode is the visible rect mapped back through the
 * inverse of both matrices, so the baseRect clamp model keeps working
 * unchanged.
 *
 * Ultra HDR: when gain-enabled, the matching sub-rectangle of the gain
 * map JPEG is decoded alongside and attached to the region bitmap with
 * the gain map metadata taken from a small template decode, so the
 * system applies the gain map exactly as it does for a full decode.
 */
class RegionImageView extends ImageView {

    public RegionImageView(android.content.Context c) {
        super(c);
    }

    /** Cap for a base region decode (pixels). ~32 MB ARGB. */
    private static final long MAX_REGION_PX = 8_000_000L;
    /** Cap for the gain map region decode (gain maps are smooth). */
    private static final long MAX_GAIN_PX = 4_000_000L;

    private BitmapRegionDecoder dec;        // base image
    private BitmapRegionDecoder gainDec;    // gain map JPEG stream (nullable)
    private BitmapFactory.Options opts = new BitmapFactory.Options();
    private int rawW, rawH;                 // raw pixel dimensions
    private int dispW, dispH;               // upright display dimensions
    private int gainRawW, gainRawH;         // gain map stream dimensions
    private int orientation = 1;            // EXIF 1..8
    private Gainmap gainTemplate;           // metadata source (small decode)
    private boolean gainEnabled;

    private final Matrix rot = new Matrix();     // raw -> upright
    private final Matrix invRot = new Matrix();
    private boolean rotNeeded;

    // decode cache: the last decoded region, reused while the visible
    // rect stays inside it at an equal-or-finer sample
    private Bitmap cache;
    private final Rect cacheRect = new Rect();
    private int cacheSample;
    private Bitmap cacheGain;               // gain contents for cacheRect
    private int gainTried;                  // 0 = no, 1 = ok, 2 = failed
    private boolean gestureActive;          // pinch/pan/fling in progress
    private Bitmap overview;                // 整图首帧：手势期间零解码的背景
    private int overviewSample;

    private final Rect visRaw = new Rect();
    private final Rect tmpR = new Rect();
    private final RectF tmpF = new RectF();
    private final Matrix invM = new Matrix();
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);

    // ------------------------------------------------------------- source

    void setRegionSource(BitmapRegionDecoder dec, BitmapRegionDecoder gainDec,
            int rawW, int rawH, int gainRawW, int gainRawH,
            int orientation, Gainmap gainTemplate, BitmapFactory.Options opts) {
        clearSource();
        this.dec = dec;
        this.gainDec = gainDec;
        this.rawW = rawW;
        this.rawH = rawH;
        this.gainRawW = gainRawW;
        this.gainRawH = gainRawH;
        this.orientation = orientation >= 1 && orientation <= 8
                ? orientation : 1;
        this.gainTemplate = gainTemplate;
        if (opts != null) {
            this.opts = opts;
        }
        buildRot();
        setImageDrawable(null);   // drop any plain bitmap (gain view)
        invalidate();
    }

    /** Release decoders and cached pixels; the source may not be used after. */
    void clearSource() {
        setGestureActive(false);
        recycleCache();
        if (dec != null) {
            dec.recycle();
            dec = null;
        }
        if (gainDec != null) {
            gainDec.recycle();
            gainDec = null;
        }
        gainTemplate = null;
        gainEnabled = false;
        rawW = rawH = dispW = dispH = gainRawW = gainRawH = 0;
        orientation = 1;
        rotNeeded = false;
    }

    private void recycleCache() {
        if (overview != null && overview != cache && !overview.isRecycled()) {
            overview.recycle();
        }
        overview = null;
        overviewSample = 0;
        if (cache != null && !cache.isRecycled()) {
            cache.setGainmap(null);
            cache.recycle();
        }
        if (cacheGain != null && !cacheGain.isRecycled()) {
            cacheGain.recycle();
        }
        cache = null;
        cacheGain = null;
        cacheRect.setEmpty();
        cacheSample = 0;
        gainTried = 0;
    }

    boolean isRegionMode() {
        return dec != null && getDrawable() == null;
    }

    int getDisplayWidth() {
        return dispW;
    }

    int getDisplayHeight() {
        return dispH;
    }

    int getGainRawWidth() {
        return gainRawW;
    }

    int getGainRawHeight() {
        return gainRawH;
    }

    /** Attach (or detach) the gain map on every decoded region. */
    void setGainEnabled(boolean on) {
        if (gainEnabled != on) {
            gainEnabled = on;
            invalidate();
        }
    }

    /** 手势进行中：粗采样重绘；转 false 时补一帧清晰解码。 */
    void setGestureActive(boolean active) {
        if (gestureActive != active) {
            gestureActive = active;
            if (!active) {
                invalidate();
            }
        }
    }

    /** Show a whole (small) bitmap instead of a region — gain view. */
    void setPlainBitmap(Bitmap bm) {
        if (bm == null) {
            // setImageBitmap(null) can leave a non-null empty drawable
            // behind, which would defeat isRegionMode() — force null
            setImageDrawable(null);
        } else {
            setImageBitmap(bm);
        }
    }

    // ----------------------------------------------------- image matrix
    // ImageView.getImageMatrix() returns mDrawMatrix, which configureBounds()
    // resets to null whenever the drawable is null — i.e. always in region
    // mode — so it would hand out an identity matrix and defeat the fit/zoom
    // transform. Keep our own copy of what ZoomHandler sets instead.
    private final Matrix userMatrix = new Matrix();

    @Override
    public void setImageMatrix(Matrix m) {
        super.setImageMatrix(m);
        if (m != null) {
            userMatrix.set(m);
        } else {
            userMatrix.reset();
        }
    }

    @Override
    public Matrix getImageMatrix() {
        return userMatrix;
    }

    // ---------------------------------------------------------- orientation

    private void buildRot() {
        rot.reset();
        invRot.reset();
        dispW = rawW;
        dispH = rawH;
        rotNeeded = orientation >= 2;
        if (!rotNeeded) {
            return;
        }
        float[] v;
        switch (orientation) {
            case 2:  v = new float[]{-1, 0, rawW,  0,  1, 0}; break;
            case 3:  v = new float[]{-1, 0, rawW,  0, -1, rawH}; break;
            case 4:  v = new float[]{ 1, 0, 0,    0, -1, rawH}; break;
            case 5:  v = new float[]{ 0, 1, 0,    1,  0, 0}; dispW = rawH; dispH = rawW; break;
            case 6:  v = new float[]{ 0,-1, rawH, 1,  0, 0}; dispW = rawH; dispH = rawW; break;
            case 7:  v = new float[]{ 0,-1, rawH,-1,  0, rawW}; dispW = rawH; dispH = rawW; break;
            default: v = new float[]{ 0, 1, 0,   -1,  0, rawW}; dispW = rawH; dispH = rawW; break; // 8
        }
        Matrix m = new Matrix();
        m.setValues(new float[]{
                v[0], v[1], v[2],
                v[3], v[4], v[5],
                0, 0, 1});
        rot.set(m);
        m.invert(invRot);
    }

    // -------------------------------------------------------------- draw

    @Override
    protected void onDraw(Canvas canvas) {
        // plain-bitmap mode (gain view) draws through ImageView normally;
        // region mode takes over only while no drawable is set
        if (dec == null || dec.isRecycled() || rawW <= 0
                || getDrawable() != null) {
            super.onDraw(canvas);
            return;
        }
        int vw = getWidth();
        int vh = getHeight();
        Matrix m = getImageMatrix();
        if (vw <= 0 || vh <= 0 || m == null || !m.invert(invM)) {
            return;
        }
        // visible rect: view space -> upright display space -> raw pixels
        tmpF.set(0, 0, vw, vh);
        invM.mapRect(tmpF);
        float l = Math.max(0, tmpF.left);
        float t = Math.max(0, tmpF.top);
        float r = Math.min(dispW, tmpF.right);
        float b = Math.min(dispH, tmpF.bottom);
        if (r <= l || b <= t) {
            return;
        }
        if (rotNeeded) {
            tmpF.set(l, t, r, b);
            invRot.mapRect(tmpF);
            l = tmpF.left;
            t = tmpF.top;
            r = tmpF.right;
            b = tmpF.bottom;
        }
        int rl = clampi((int) Math.floor(l), 0, rawW);
        int rt = clampi((int) Math.floor(t), 0, rawH);
        int rr = clampi((int) Math.ceil(r), 0, rawW);
        int rb = clampi((int) Math.ceil(b), 0, rawH);
        if (rr <= rl || rb <= rt) {
            return;
        }
        visRaw.set(rl, rt, rr, rb);

        // decode sample: decoded pixels ~= up to 2x the view per axis,
        // then hard-capped so one region never exceeds MAX_REGION_PX
        int mx = Math.max(1, visRaw.width() / 2);
        int my = Math.max(1, visRaw.height() / 2);
        int dl = Math.max(0, rl - mx);
        int dt = Math.max(0, rt - my);
        int dr = Math.min(rawW, rr + mx);
        int db = Math.min(rawH, rb + my);
        int sample = 1;
        int need = Math.max(divCeil(dr - dl, 2 * vw), divCeil(db - dt, 2 * vh));
        while (sample < need) {
            sample <<= 1;
        }
        while ((long) (dr - dl) * (db - dt) / ((long) sample * sample)
                > MAX_REGION_PX) {
            sample <<= 1;
        }
        // 手势进行中降一档采样（省 3/4 像素），松手后补清晰帧
        if (gestureActive && sample < 8) {
            sample <<= 1;
        }
        // 手势期间不触发解码：当前缓存盖不住可视区（或请求整图）时
        // 退回整图概览当背景，松手后再补清晰帧
        if (overview != null && !overview.isRecycled()) {
            boolean ok = cache != null && !cache.isRecycled()
                    && cacheSample <= sample && cacheRect.contains(visRaw);
            boolean full = dl <= 0 && dt <= 0 && dr >= rawW && db >= rawH;
            if (!ok && (gestureActive || full)) {
                useOverview();
                ok = true;
            }
            if (ok && cache == overview && sample < overviewSample) {
                sample = overviewSample;
            }
        }

        if (!ensureCache(visRaw, sample, dl, dt, dr, db)) {
            return;
        }

        canvas.save();
        canvas.concat(m);
        if (rotNeeded) {
            canvas.concat(rot);
        }
        ensureGain();
        // cache holds cacheRect at 1/cacheSample scale — map it back
        // into raw pixel coordinates before the rot/view transforms
        canvas.translate(cacheRect.left, cacheRect.top);
        canvas.scale(cacheSample, cacheSample);
        canvas.drawBitmap(cache, 0, 0, paint);
        canvas.restore();
    }

    /**
     * Make sure `cache` covers `want` at a sample at least as sharp as
     * `sample`; decode the expanded rect otherwise.  The cached bitmap
     * is recycled in place through inBitmap when the size allows.
     */
    private boolean ensureCache(Rect want, int sample,
            int dl, int dt, int dr, int db) {
        if (cache != null && !cache.isRecycled() && cacheSample <= sample
                && cacheRect.contains(want)) {
            return true;
        }
        opts.inJustDecodeBounds = false;
        opts.inSampleSize = sample;
        // never pass inBitmap: BitmapRegionDecoder hands back the reused
        // bitmap even when its size cannot match the requested region,
        // silently corrupting cacheRect's contract
        opts.inBitmap = null;
        Bitmap out = null;
        tmpR.set(dl, dt, dr, db);
        try {
            out = dec.decodeRegion(tmpR, opts);
        } catch (Throwable t) {
            android.util.Log.w("HdrBridge", "region decode failed "
                    + tmpR + " s" + sample + ": " + t);
            return false;
        }
        if (out == null) {
            android.util.Log.w("HdrBridge", "region decode returned null "
                    + tmpR + " s" + sample);
            return false;
        }
        cache = out;
        cacheRect.set(dl, dt, dr, db);
        cacheSample = sample;
        if (dl <= 0 && dt <= 0 && dr >= rawW && db >= rawH) {
            overview = out;     // 整图首帧：之后手势/复位都靠它免解码
            overviewSample = sample;
        }
        android.util.Log.i("HdrBridge", "region " + dl + "," + dt + ","
                + dr + "," + db + " s" + sample + " ["
                + (dr - dl) + "x" + (db - dt) + "] -> "
                + out.getWidth() + "x" + out.getHeight()
                + (out.hasGainmap() ? " +gain" : ""));
        // gain region belongs to the old rect — drop the reference only,
        // the overview's gain map may still point at it
        cacheGain = null;
        gainTried = 0;
        return true;
    }

    /** 本帧改由整图概览提供，不解码。 */
    private void useOverview() {
        if (cache != overview) {
            cache = overview;
            cacheRect.set(0, 0, rawW, rawH);
            cacheSample = overviewSample;
            cacheGain = null;
            gainTried = 0;
        }
    }

    /**
     * Attach the gain map matching cacheRect to the cached bitmap.
     * The gain map sub-rectangle is the cache rect scaled by the
     * gain/base size ratio; metadata comes from the template decode.
     */
    private void ensureGain() {
        boolean want = gainEnabled && gainDec != null
                && gainRawW > 0 && gainRawH > 0;
        if (!want) {
            if (cache.getGainmap() != null) {
                cache.setGainmap(null);
            }
            return;
        }
        if (cacheGain == null && gainTried == 0) {
            gainTried = 1;
            float sx = gainRawW / (float) rawW;
            float sy = gainRawH / (float) rawH;
            int gl = clampi((int) Math.floor(cacheRect.left * sx), 0, gainRawW);
            int gt = clampi((int) Math.floor(cacheRect.top * sy), 0, gainRawH);
            int gr = clampi((int) Math.ceil(cacheRect.right * sx), 0, gainRawW);
            int gb = clampi((int) Math.ceil(cacheRect.bottom * sy), 0, gainRawH);
            if (gr > gl && gb > gt) {
                int gs = 1;
                while ((long) (gr - gl) * (gb - gt) / ((long) gs * gs)
                        > MAX_GAIN_PX) {
                    gs <<= 1;
                }
                BitmapFactory.Options go = new BitmapFactory.Options();
                go.inSampleSize = gs;
                go.inPreferredColorSpace = opts.inPreferredColorSpace;
                tmpR.set(gl, gt, gr, gb);
                try {
                    Bitmap g = gainDec.decodeRegion(tmpR, go);
                    if (g != null) {
                        cacheGain = g;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (cacheGain == null) {
                gainTried = 2;
            }
        }
        if (cacheGain == null) {
            if (cache.getGainmap() != null) {
                cache.setGainmap(null);
            }
            return;
        }
        Gainmap gm = MainActivity.rebuildGainmap(gainTemplate, cacheGain);
        cache.setGainmap(gm);
    }

    private static int clampi(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static int divCeil(int a, int b) {
        return b <= 0 ? 1 : (a + b - 1) / b;
    }
}
