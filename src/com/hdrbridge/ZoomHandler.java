package com.hdrbridge;

import android.graphics.Matrix;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.ImageView;

/**
 * Pinch-to-zoom + single-finger pan + tap handling for the image view.
 * Kept as a top-level class to dodge a D8 bug with inner classes.
 *
 * Boundary model: reset() fit-centers the bitmap into the view and
 * remembers that rect as baseRect.  Every subsequent zoom/pan must keep
 * the transformed image rect *containing* baseRect — the image may grow
 * beyond it and pan around, but never shrink below it or slide out of
 * it.  There is no forced re-centering anywhere except reset() itself.
 */
class ZoomHandler implements View.OnTouchListener,
        ScaleGestureDetector.OnScaleGestureListener {

    private final MainActivity activity;
    private final ImageView imageView;
    private final ScaleGestureDetector detector;
    private final android.view.GestureDetector gesture;
    private final android.graphics.Matrix matrix = new android.graphics.Matrix();

    /** FIT_CENTER baseline set by reset(); the clamp boundary. */
    private final RectF baseRect = new RectF();

    private float scale = 1f;       // relative to the fit-center baseline
    private boolean scaling;
    private boolean panning;
    private boolean gestureDone;    // pinch ended, waiting for all fingers up
    private boolean pinchSeen;      // any multi-touch in this gesture
    private float lastX, lastY;
    private float downX, downY;
    private long downTime;

    // inertia after a fling; runs on the view's animation clock
    private boolean flinging;
    // true while pinch/pan/fling drives the view (coarse sampling)
    private boolean gestureActive;
    private float flingVx, flingVy;
    private long lastFrame;
    private Runnable flingTick;      // assigned in ctor (lambda, no anon class)

    ZoomHandler(MainActivity activity, ImageView imageView) {
        this.activity = activity;
        this.imageView = imageView;
        this.detector = new ScaleGestureDetector(activity, this);
        flingTick = () -> {
            if (!flinging) {
                return;
            }
            long now = android.os.SystemClock.uptimeMillis();
            float dt = Math.min(0.05f, (now - lastFrame) / 1000f);
            lastFrame = now;
            matrix.postTranslate(flingVx * dt, flingVy * dt);
            clamp();
            imageView.setImageMatrix(matrix);
            float decay = (float) Math.exp(-4.5f * dt);
            flingVx *= decay;
            flingVy *= decay;
            if (Math.abs(flingVx) > 30f || Math.abs(flingVy) > 30f) {
                imageView.postOnAnimation(flingTick);
            } else {
                flinging = false;
                updateGestureActive();
            }
        };
        this.gesture = new android.view.GestureDetector(activity,
                new ZoomGesture(this));
        imageView.setScaleType(ImageView.ScaleType.MATRIX);
        imageView.setOnTouchListener(this);
    }

    // ------------------------------------------- image dimensions / state

    /** Upright image width as ZoomHandler should see it. */
    private int imgWidth() {
        if (imageView instanceof RegionImageView) {
            RegionImageView rv = (RegionImageView) imageView;
            if (rv.isRegionMode()) {
                return rv.getDisplayWidth();
            }
        }
        android.graphics.Bitmap bm = currentBitmap();
        return bm == null ? 0 : bm.getWidth();
    }

    private int imgHeight() {
        if (imageView instanceof RegionImageView) {
            RegionImageView rv = (RegionImageView) imageView;
            if (rv.isRegionMode()) {
                return rv.getDisplayHeight();
            }
        }
        android.graphics.Bitmap bm = currentBitmap();
        return bm == null ? 0 : bm.getHeight();
    }

    private boolean hasImage() {
        if (imageView instanceof RegionImageView
                && ((RegionImageView) imageView).isRegionMode()) {
            return true;
        }
        return imageView.getDrawable() != null;
    }

    /** Coarse-sample decoding while the fingers move; sharp frame on idle. */
    private void updateGestureActive() {
        boolean a = scaling || panning || flinging;
        if (a != gestureActive) {
            gestureActive = a;
            if (imageView instanceof RegionImageView) {
                ((RegionImageView) imageView).setGestureActive(a);
            }
        }
    }

    // ------------------------------------------------------- tap / double

    void onTap() {
        if (pinchSeen || panning || scaling) {
            return;
        }
        // a held-then-released touch is not a tap
        if (System.currentTimeMillis() - downTime > 400) {
            return;
        }
        if (!hasImage()) {
            activity.onImageTap();          // pick image
        } else if (scale > 1.01f) {
            reset();                        // zoomed: fit back
        } else {
            activity.onImageTap();          // toggle controls
        }
    }

    void onDoubleTapAt(android.view.MotionEvent e) {
        if (pinchSeen || scaling || !hasImage()) {
            return;
        }
        flinging = false;
        if (scale > 1.01f) {
            reset();
            return;
        }
        // fit -> zoom to 3x about the tap point
        float target = 3f;
        float f = target / scale;
        scale = target;
        matrix.postScale(f, f, e.getX(), e.getY());
        clamp();
        imageView.setImageMatrix(matrix);
    }

    // ------------------------------------------------------------- fling

    void startFling(float vx, float vy) {
        if (pinchSeen || scaling || scale <= 1.01f || !hasImage()) {
            return;
        }
        flinging = true;
        updateGestureActive();
        flingVx = vx;
        flingVy = vy;
        lastFrame = android.os.SystemClock.uptimeMillis();
        imageView.postOnAnimation(flingTick);
    }

    /**
     * Fit-center the bitmap into the view and remember the resulting
     * rect as the clamp boundary.  The only place position is set.
     */
    void reset() {
        scale = 1f;
        flinging = false;
        updateGestureActive();
        matrix.reset();
        float vw = imageView.getWidth();
        float vh = imageView.getHeight();
        float iw = imgWidth();
        float ih = imgHeight();
        if (iw > 0 && ih > 0 && vw > 0 && vh > 0) {
            float s = Math.min(vw / iw, vh / ih);
            float tx = (vw - iw * s) / 2f;
            float ty = (vh - ih * s) / 2f;
            matrix.setScale(s, s);
            matrix.postTranslate(tx, ty);
            baseRect.set(tx, ty, tx + iw * s, ty + ih * s);
        } else {
            baseRect.set(0, 0, vw, vh);
        }
        imageView.setImageMatrix(matrix);
        android.util.Log.i("HdrBridge",
                "zoom reset view=" + (int) vw + "x" + (int) vh
                        + " base=" + baseRect);
    }

    private android.graphics.Bitmap currentBitmap() {
        android.graphics.drawable.Drawable d = imageView.getDrawable();
        return (d instanceof android.graphics.drawable.BitmapDrawable)
                ? ((android.graphics.drawable.BitmapDrawable) d).getBitmap()
                : null;
    }

    // ------------------------------------------------------- clamping

    /**
     * Adjust translation so the transformed image rect contains
     * baseRect.  Pure translation clamp — never changes scale, never
     * re-centers, so it is idempotent and cannot cause jumps on its own
     * (if the rect already contains baseRect, nothing moves).
     *
     * image rect = [tx, ty, tx + bw*msx, ty + bh*msy]
     * contain baseRect means:
     *   tx <= baseRect.left    and  tx + iw >= baseRect.right
     *   ty <= baseRect.top     and  ty + ih >= baseRect.bottom
     * => tx in [baseRect.right - iw, baseRect.left]
     *    ty in [baseRect.bottom - ih, baseRect.top]
     * (interval non-empty exactly when iw >= baseRect.width(), which
     * holds because scale never goes below 1x the baseline.)
     */
    private void clamp() {
        int iw0 = imgWidth();
        int ih0 = imgHeight();
        if (iw0 <= 0 || baseRect.width() <= 0) return;

        float[] m = new float[9];
        matrix.getValues(m);
        float iw = iw0 * m[Matrix.MSCALE_X];
        float ih = ih0 * m[Matrix.MSCALE_Y];

        float tx = m[Matrix.MTRANS_X];
        float ty = m[Matrix.MTRANS_Y];

        float minTx = baseRect.right - iw;
        float maxTx = baseRect.left;
        if (iw >= baseRect.width() && minTx <= maxTx) {
            tx = Math.min(maxTx, Math.max(minTx, tx));
        }
        float minTy = baseRect.bottom - ih;
        float maxTy = baseRect.top;
        if (ih >= baseRect.height() && minTy <= maxTy) {
            ty = Math.min(maxTy, Math.max(minTy, ty));
        }

        m[Matrix.MTRANS_X] = tx;
        m[Matrix.MTRANS_Y] = ty;
        matrix.setValues(m);
    }

    // ------------------------------------------------- scale gesture

    @Override
    public boolean onScale(ScaleGestureDetector d) {
        float f = d.getScaleFactor();
        float ns = Math.max(1f, Math.min(10f, scale * f));
        f = ns / scale;
        if (f == 1f) return true;
        scale = ns;
        matrix.postScale(f, f, d.getFocusX(), d.getFocusY());
        clamp();
        imageView.setImageMatrix(matrix);
        return true;
    }

    @Override
    public boolean onScaleBegin(ScaleGestureDetector d) {
        flinging = false;
        scaling = true;
        updateGestureActive();
        return true;
    }

    @Override
    public void onScaleEnd(ScaleGestureDetector d) {
        android.util.Log.i("HdrBridge", "scaleEnd scale=" + scale);
        scaling = false;
        panning = false;
        // fingers lift one at a time: the surviving finger's small
        // movements must not start a pan — ignore them until ACTION_UP
        gestureDone = true;
        updateGestureActive();
        clamp();
        imageView.setImageMatrix(matrix);
    }

    // ------------------------------------------------------- touch

    @Override
    public boolean onTouch(View v, MotionEvent e) {
        android.util.Log.i("HdrBridge", "touch a=" + e.getActionMasked()
                + " n=" + e.getPointerCount() + " scale=" + scale
                + " scaling=" + scaling + " panning=" + panning);
        gesture.onTouchEvent(e);
        detector.onTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                flinging = false;
                downTime = System.currentTimeMillis();
                downX = e.getX();
                downY = e.getY();
                lastX = e.getX();
                lastY = e.getY();
                pinchSeen = false;
                panning = false;
                gestureDone = false;
                updateGestureActive();
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                // second finger down: this gesture is a pinch, never a tap
                pinchSeen = true;
                downTime = 0;
                break;
            case MotionEvent.ACTION_MOVE:
                // pan only when zoomed in and not mid-pinch; a pinch's
                // translation is handled by postScale's focus
                if (scale > 1.01f && !scaling && !gestureDone) {
                    float dx = e.getX() - lastX;
                    float dy = e.getY() - lastY;
                    if (!panning) {
                        float ddx = e.getX() - downX;
                        float ddy = e.getY() - downY;
                        float dens = activity.getResources()
                                .getDisplayMetrics().density;
                        if (Math.abs(ddx) > dens * 6
                                || Math.abs(ddy) > dens * 6) {
                            panning = true;
                            updateGestureActive();
                        }
                    }
                    if (panning) {
                        matrix.postTranslate(dx, dy);
                        clamp();
                        imageView.setImageMatrix(matrix);
                    }
                }
                lastX = e.getX();
                lastY = e.getY();
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                // tap / double-tap / fling are dispatched by the
                // GestureDetector callbacks; release the pan flag so the
                // gesture can end (sharp re-decode) once a fling stops
                panning = false;
                gestureDone = false;
                updateGestureActive();
                break;
        }
        return true;
    }
}
