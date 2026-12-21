package com.hdrbridge;

import android.view.GestureDetector;
import android.view.MotionEvent;

/**
 * Tap / double-tap / fling callbacks for ZoomHandler. Top-level on
 * purpose: D8 fails on anonymous and inner classes in this project
 * (see the note in ZoomHandler), so the listener lives in its own file.
 */
class ZoomGesture extends GestureDetector.SimpleOnGestureListener {

    private final ZoomHandler z;

    ZoomGesture(ZoomHandler z) {
        this.z = z;
    }

    @Override
    public boolean onDown(MotionEvent e) {
        return true;
    }

    @Override
    public boolean onSingleTapConfirmed(MotionEvent e) {
        z.onTap();
        return true;
    }

    @Override
    public boolean onDoubleTap(MotionEvent e) {
        z.onDoubleTapAt(e);
        return true;
    }

    @Override
    public boolean onFling(MotionEvent e1, MotionEvent e2,
            float vx, float vy) {
        z.startFling(vx, vy);
        return true;
    }
}
