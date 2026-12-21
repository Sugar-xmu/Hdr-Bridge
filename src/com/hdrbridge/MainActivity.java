package com.hdrbridge;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Gainmap;
import android.graphics.Matrix;
import android.graphics.drawable.GradientDrawable;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Log;
import android.util.TypedValue;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.hdrbridge.core.Avif;
import com.hdrbridge.core.Hdr;
import com.hdrbridge.core.Jpeg;
import com.hdrbridge.core.Jxl;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Main page: Ultra HDR viewer.
 *
 * <p>Reached from the launcher or through the "open with" entries.
 * Shows one of three renditions of the selected photo — full uHDR
 * (base layer with the gain map attached, HDR colour-mode window),
 * the plain base layer, or the gain map itself (in colour for
 * three-channel maps, grey for single-channel) — plus an EV
 * line-chart histogram of the composed uHDR rendering (base x gain
 * map, SDR/HDR split at 0 EV, display capacity bar) and a compact
 * info line. The top row links to the converter page.
 */
public class MainActivity extends Activity {

    private static final int PICK = 1;
    private static final int VIEW_MAX = 2048;
    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();

    private static final String TAG = "HdrBridge";
    private static final int M_HDR = 0;
    private static final int M_BASE = 1;
    private static final int M_GAIN = 2;

    private static final String C_BG = "#1E1E1E";
    private static final String C_BORDER = "#4A4A4A";
    private static final String C_MUTED = "#888888";
    private static final String C_OK = "#66BB6A";

    private Uri srcUri;
    private String srcName = "";
    private String srcColorSpace = "sRGB";
    private Bitmap base;
    private Gainmap gainmap;
    private Bitmap gainVis;
    private String gainCfg;
    private float[] gainStats;
    private boolean hasMpf;
    private boolean hasIso;
    private boolean hasHdrgm;
    /** Colour transfer of the decoded base layer (Hdr.SDR / PQ / HLG). */
    private int baseTransfer = Hdr.SDR;
    /** The base layer is already HDR: no gain map, uHDR == Base. */
    private boolean hdrBase;
    /** Container metadata for AVIF/HEIF carriers, null for JPEG. */
    private Avif.Info avifInfo;
    /** Reference peak used to interpret HLG (its curve is relative). */
    /** Brightest code in the base layer, in absolute cd/m². */
    private float peakNit;
    private int mode = M_BASE;
    private int pendingMode = -1;

    // region-decoded path (huge images): no full-size `base` bitmap;
    // dimensions and gain map live in the RegionImageView instead
    private boolean regionActive;
    private int gainRawW = -1;             // true gain map stream size
    private int gainRawH = -1;

    private int[] histR = new int[256];        // uHDR (gainmap applied)
    private int[] histG = new int[256];
    private int[] histB = new int[256];
    private int histMax = 1;
    private int[] histSR = new int[256];       // Base (raw SDR pixels)
    private int[] histSG = new int[256];
    private int[] histSB = new int[256];
    private int histSMax = 1;

    private ImageView imageView;
    private TextView empty;
    private HistogramView hist;
    private TextView info;
    private LinearLayout topBar;
    private LinearLayout topRow1;   // 完整 uHDR | Base
    private LinearLayout topRow2;   // 增益图 | 打开…
    private TextView btnHdr;
    private TextView btnBase;
    private TextView btnGain;
    private TextView btnOpen;
    private ZoomHandler zoomHandler;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Claim our own external files dir so shell-pushed files become readable
        // (MediaProvider registers the package's dir on first access).
        try {
            getExternalFilesDir(null);
        } catch (Exception ignored) {
        }
        // let full-screen content draw into the punch-hole/cutout region
        // once the status bar is hidden (HyperOS top dots live in the
        // status bar layer and disappear with it)
        getWindow().getAttributes().layoutInDisplayCutoutMode =
                LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        // transparent floating action bar: it overlays the picture instead
        // of squeezing it, so hiding it changes no layout at all
        getWindow().addFlags(LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        android.app.ActionBar ab = getActionBar();
        if (ab != null) {
            ab.setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(0x00000000));
            ab.setDisplayShowTitleEnabled(false);
            ab.setElevation(0f);
        }
        // transparent bars: the picture extends edge-to-edge underneath
        // them; system-bar insets are consumed (root padding 0) so
        // toggling immersion can never shift the picture around
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(0x40000000);
        getWindow().getDecorView().setOnApplyWindowInsetsListener(
                (v, insets) -> v.onApplyWindowInsets(insets
                        .consumeSystemWindowInsets()
                        .consumeStableInsets()));
        getWindow().getDecorView().requestApplyInsets();
        setContentView(buildUi());
        getWindow().getDecorView().post(() -> {
            hist.setCapacity(displayCapacityEv());
            layoutButtons();
        });
        // hide the status bar right away in fullscreen — the button row
        // sits at the window top and would otherwise collide with it
        if (!isInMultiWindowMode()) {
            hideSystemBars();
        }
        pendingMode = getIntent().getIntExtra("mode", -1);
        Uri u = getIntent().getData();
        if (u == null) {
            Object s = getIntent().getParcelableExtra(Intent.EXTRA_STREAM);
            if (s instanceof Uri) {
                u = (Uri) s;
            }
        }
        if (u != null) {
            loadUri(u);
        }
    }

    /** Handle a VIEW intent delivered to an already-running instance. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        int m = intent.getIntExtra("mode", -1);
        if (m >= 0) {
            pendingMode = m;
        }
        Uri u = intent.getData();
        if (u == null) {
            // share sheet sends the image in EXTRA_STREAM
            u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        }
        if (u != null) {
            loadUri(u);
        }
    }

    /**
     * Toggle full immersion: hide/show the action bar (the HdrBridge
     * title) together with the system bars. In gesture-navigation mode
     * the bottom gesture bar is hidden as well; with classic 3-button
     * navigation the nav bar stays visible — Xiaomi's guidance is to
     * only apply nav-bar immersion in gesture mode.
     */
    private void applyImmersive(boolean hide) {
        android.app.ActionBar ab = getActionBar();
        if (ab != null) {
            if (hide) {
                ab.hide();
            } else {
                ab.show();
            }
        }
        if (hide) {
            hideSystemBars();
        } else if (!isInMultiWindowMode()) {
            // restore bars only in real fullscreen; freeform windows
            // are managed by the system caption bar
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    /**
     * Hide the status bar permanently for this window — HyperOS keeps
     * restoring it on the first tap regardless of flags, so we use
     * both the modern WindowInsetsController (the only way to hide
     * status bars on Android 15+) and the legacy flags as a fallback.
     */
    private void hideSystemBars() {
        View decor = getWindow().getDecorView();
        // legacy flags (still honoured on Android 12–14, ignored on 15+)
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        // modern API — required on Android 15+ where the legacy flags
        // are deprecated and no longer hide the status bar
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            int types = WindowInsets.Type.statusBars();
            // only hide the nav bar in gesture mode; Xiaomi guidance
            // is to leave 3-button nav visible
            if (gestureNav()) {
                types |= WindowInsets.Type.navigationBars();
            }
            c.hide(types);
            c.setSystemBarsBehavior(
                    WindowInsetsController
                            .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    /**
     * Re-assert the hidden status bar after the window regains focus —
     * HyperOS restores the bar on the first tap regardless of flags,
     * so we hide it again from onWindowFocusChanged.
     */
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !isInMultiWindowMode()) {
            hideSystemBars();
            layoutButtons();
        }
    }

    /** HyperOS/MIUI secure setting: 1 = gesture nav, 0 = 3-button. */
    private boolean gestureNav() {
        try {
            return android.provider.Settings.Secure.getInt(
                    getContentResolver(), "force_fsg_nav_bar", 1) == 1;
        } catch (Throwable t) {
            return true;
        }
    }

    /** Freeform/rotation resize without restart (Xiaomi doc §9). */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (hist == null) {
            return;
        }
        float dens = getResources().getDisplayMetrics().density;
        int sh = (int) (newConfig.screenHeightDp * dens);
        int sw = (int) (newConfig.screenWidthDp * dens);
        // keep the 2:1 aspect: height = 1/5 screen, but shrink both
        // dims together if width would exceed half the screen
        int hh = Math.min(sh / 5, sw / 4);
        int hw = hh * 2;
        FrameLayout.LayoutParams hl =
                (FrameLayout.LayoutParams) hist.getLayoutParams();
        hl.width = hw;
        hl.height = hh;
        hist.setLayoutParams(hl);
        hist.setTranslationX(0);
        hist.setTranslationY(0);
        // screen dims changed: the remembered zoom baseline is stale,
        // but the view has not been re-laid-out yet — reset on the next
        // frame so getWidth()/getHeight() reflect the new size (also
        // covers tablet freeform window resizes)
        if (zoomHandler != null && (base != null || regionActive)) {
            imageView.post(() -> zoomHandler.reset());
        }
    }

    /**
     * Lay out the button rows: try one row first, fall back to two if
     * the available width (window minus cutout safe insets) is too
     * narrow. Handles punch-holes on the left, right, or top edge.
     */
    private void layoutButtons() {
        if (topBar == null || topRow1 == null || topRow2 == null) {
            return;
        }
        View decor = getWindow().getDecorView();
        WindowInsets insets = decor.getRootWindowInsets();
        int safeLeft = 0;
        int safeRight = 0;
        int safeTop = 0;
        if (insets != null && insets.getDisplayCutout() != null) {
            safeLeft = insets.getDisplayCutout().getSafeInsetLeft();
            safeRight = insets.getDisplayCutout().getSafeInsetRight();
            safeTop = insets.getDisplayCutout().getSafeInsetTop();
        }
        int pad = dp(12);
        int avail = decor.getWidth() - safeLeft - safeRight - 2 * pad;
        if (avail <= 0) {
            return;
        }
        // measure the four buttons at their natural width
        int w1 = measureWidth(btnHdr) + measureWidth(btnBase);
        int w2 = measureWidth(btnGain) + measureWidth(btnOpen);
        if (Math.max(w1, w2) <= avail) {
            // everything fits on one row: three mode buttons left,
            // 打开… pushed to the right edge
            topRow1.removeAllViews();
            topRow2.removeAllViews();
            addBtn(topRow1, btnHdr);
            addBtn(topRow1, btnBase);
            addBtn(topRow1, btnGain);
            View spacer = new View(this);
            topRow1.addView(spacer, new LinearLayout.LayoutParams(
                    0, 0, 1));
            addBtn(topRow1, btnOpen);
            topRow2.setVisibility(View.GONE);
        } else {
            // two rows: mode buttons left, 打开… right on row 1
            topRow1.removeAllViews();
            topRow2.removeAllViews();
            addBtn(topRow1, btnHdr);
            addBtn(topRow1, btnBase);
            View spacer = new View(this);
            topRow1.addView(spacer, new LinearLayout.LayoutParams(
                    0, 0, 1));
            addBtn(topRow1, btnOpen);
            addBtn(topRow2, btnGain);
            topRow2.setVisibility(View.VISIBLE);
        }
        // dodge the punch-hole: push the button block below the cutout
        // and away from left/right holes
        topBar.setPadding(Math.max(pad, safeLeft),
                Math.max(pad, safeTop), Math.max(pad, safeRight), 0);
    }

    private int measureWidth(View v) {
        v.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        return v.getMeasuredWidth() + dp(8); // + right margin
    }

    // ------------------------------------------------------------------ UI
    private View buildUi() {
        // fullscreen black stage: image fills the screen, all controls are
        // transparent overlays; tapping the image hides/shows them
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        rootView = root;
        // freeform bars (Xiaomi doc §5): pad by system-bar insets so the
        // handle bars never cover the picture; in immersive mode they are
        // 0 so the stage stays edge-to-edge. The window is already
        // edge-to-edge via transparent bars, so no flag-throwing layout
        // jump can happen when the controls toggle.
        root.setFitsSystemWindows(true);

        imageView = new RegionImageView(this);
        zoomHandler = new ZoomHandler(this, imageView);
        root.addView(imageView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        empty = new TextView(this);
        empty.setText("点击选择照片\n或从相册「打开方式」进入");
        empty.setTextColor(Color.parseColor(C_MUTED));
        empty.setTextSize(15);
        empty.setGravity(Gravity.CENTER);
        root.addView(empty, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        int pad = dp(12);
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.VERTICAL);
        topBar.setGravity(Gravity.START);
        topBar.setPadding(pad, pad, pad, 0);

        topRow1 = new LinearLayout(this);
        topRow1.setOrientation(LinearLayout.HORIZONTAL);
        topRow1.setGravity(Gravity.CENTER_VERTICAL);
        topRow2 = new LinearLayout(this);
        topRow2.setOrientation(LinearLayout.HORIZONTAL);
        topRow2.setGravity(Gravity.CENTER_VERTICAL);

        btnHdr = makeBtn("完整 uHDR");
        btnBase = makeBtn("Base");
        btnGain = makeBtn("增益图");
        btnOpen = makeBtn("打开…");
        btnHdr.setOnClickListener(v -> setMode(M_HDR));
        btnBase.setOnClickListener(v -> setMode(M_BASE));
        btnGain.setOnClickListener(v -> setMode(M_GAIN));
        btnOpen.setOnClickListener(v -> pickImage());
        addBtn(topRow1, btnHdr);
        addBtn(topRow1, btnBase);
        addBtn(topRow2, btnGain);
        topBar.addView(topRow1);
        topBar.addView(topRow2);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.TOP;
        root.addView(topBar, tlp);

        // the button row is already pinned to the window top (Gravity.TOP)
        // and hides with the rest of the overlay; nothing to dodge

        info = new TextView(this);
        info.setTextSize(12);
        info.setTextColor(Color.parseColor("#CCCCCC"));
        info.setMaxLines(2);
        info.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.setText("选择一张照片");
        info.setBackgroundColor(Color.argb(140, 0, 0, 0));
        info.setPadding(dp(6), dp(3), dp(6), dp(3));
        FrameLayout.LayoutParams il = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        il.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        il.bottomMargin = pad;
        root.addView(info, il);

        // histogram: floating transparent mini window, bottom-left;
        // keep 2:1 aspect: height = 1/5 screen, but shrink both dims
        // together if width would exceed half the screen (narrow phones)
        hist = new HistogramView(this);
        int sh = getResources().getDisplayMetrics().heightPixels;
        int sw = getResources().getDisplayMetrics().widthPixels;
        int hh = Math.min(sh / 5, sw / 4);
        int hw = hh * 2;
        FrameLayout.LayoutParams hl = new FrameLayout.LayoutParams(
                hw, hh);
        hl.gravity = Gravity.BOTTOM | Gravity.START;
        hl.leftMargin = pad;
        hl.bottomMargin = pad + dp(24);   // clear the info line at the bottom
        root.addView(hist, hl);

        // tap anywhere on the stage: with no image -> picker, otherwise
        // hide/show the floating controls; the histogram window forwards
        // its own taps here (and drags itself when moved)
        tapStage = () -> {
            if (base == null && !regionActive) {
                pickImage();
                return;
            }
            boolean show = topBar.getVisibility() != View.VISIBLE;
            topBar.setVisibility(show ? View.VISIBLE : View.GONE);
            info.setVisibility(show ? View.VISIBLE : View.GONE);
            hist.setVisibility(show ? View.VISIBLE : View.GONE);
            // controls hidden -> full immersion: the HdrBridge title bar
            // and status bar go away too, plus the gesture bar (小白条)
            // when the device uses full-screen gestures
            applyImmersive(!show);
        };
        // NOT setOnClickListener — that makes root clickable and its
        // onTouchEvent consumes events before children (imageView) see
        // them, killing the zoom handler. Use OnTouchListener instead:
        // it runs first, returns false, so children still get the event.
        final long[] tapDown = {0};
        final float[] tapX = {0}, tapY = {0};
        root.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    tapDown[0] = System.currentTimeMillis();
                    tapX[0] = e.getX();
                    tapY[0] = e.getY();
                    break;
                case MotionEvent.ACTION_UP:
                    long dt = System.currentTimeMillis() - tapDown[0];
                    float dx = e.getX() - tapX[0];
                    float dy = e.getY() - tapY[0];
                    float dens = getResources().getDisplayMetrics().density;
                    if (dt < 300 && Math.abs(dx) < dens * 8
                            && Math.abs(dy) < dens * 8) {
                        tapStage.run();
                    }
                    break;
            }
            return false; // never consume — let imageView handle zoom
        });
        hist.setOnClickListener(v -> tapStage.run());

        // global drag-and-drop: accept image drags from gallery/file
        // managers (Xiaomi doc pId=1594)
        root.setOnDragListener((v, event) -> {
            switch (event.getAction()) {
                case DragEvent.ACTION_DRAG_STARTED:
                    // only accept image MIME types
                    return event.getClipDescription() != null
                            && event.getClipDescription().hasMimeType(
                                    "image/*");
                case DragEvent.ACTION_DROP:
                    // request read permission on the dragged uri
                    try {
                        requestDragAndDropPermissions(event);
                    } catch (Throwable ignored) {
                    }
                    ClipData cd = event.getClipData();
                    if (cd != null && cd.getItemCount() > 0) {
                        Uri du = cd.getItemAt(0).getUri();
                        if (du != null) {
                            loadUri(du);
                            return true;
                        }
                    }
                    return false;
                default:
                    return true;
            }
        });

        updateButtons();
        return root;
    }

    private TextView makeBtn(String text) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextSize(14);
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        b.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(Color.argb(140, 18, 18, 18));
        bg.setStroke(dp(2), Color.argb(160, 90, 90, 90));
        b.setBackground(bg);
        b.setTextColor(Color.parseColor("#DDDDDD"));
        return b;
    }

    private void addBtn(LinearLayout row, TextView b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(8);
        row.addView(b, lp);
    }

    // ------------------------------------------------------------ zoom
    /** Called by ZoomHandler when the user taps the image at 1x. */
    void onImageTap() {
        if (tapStage != null) {
            tapStage.run();
        }
    }

    private Runnable tapStage;   // set in buildUi; called by zoom tap + hist tap
    private FrameLayout rootView;

    private void updateButtons() {
        boolean hasGain = gainVis != null;
        // without a gain map there is nothing above the base, so the
        // "full uHDR" view would be pixel-identical to Base
        boolean canHdr = gainmap != null;
        btnHdr.setEnabled(canHdr);
        btnGain.setEnabled(hasGain);
        btnHdr.setAlpha(canHdr ? 1f : 0.35f);
        btnGain.setAlpha(hasGain ? 1f : 0.35f);
        select(btnHdr, mode == M_HDR && canHdr);
        select(btnBase, mode == M_BASE);
        select(btnGain, mode == M_GAIN && hasGain);
    }

    private void select(TextView b, boolean on) {
        GradientDrawable bg = (GradientDrawable) b.getBackground();
        bg.setStroke(dp(2), Color.parseColor(on ? C_OK : "#5A5A5A"));
        bg.setColor(Color.parseColor(on ? "#A0232B23" : "#8C121212"));
        b.setTextColor(Color.parseColor(on ? "#FFFFFF" : "#DDDDDD"));
    }

    // ------------------------------------------------------------ rendering
    private void setMode(int m) {
        if (base == null && !regionActive) {
            return;
        }
        if (m == M_HDR && gainmap == null) {
            m = M_BASE;
        }
        if (m == M_GAIN && gainVis == null) {
            m = M_BASE;
        }
        // an absolutely-coded base (PQ/HLG) has no SDR zone to keep
        // separate, so it gets one continuous luminance axis
        hist.setAxis(hdrBase ? HistogramView.AXIS_LOG_NIT
                : HistogramView.AXIS_EV);
        RegionImageView rv = regionActive ? (RegionImageView) imageView : null;
        switch (m) {
            case M_HDR:
                if (rv != null) {
                    rv.setPlainBitmap(null);
                    rv.setGainEnabled(true);
                } else {
                    base.setGainmap(gainmap);
                    imageView.setImageBitmap(base);
                    imageView.invalidate();
                }
                showHdrIfPossible(true);
                hist.setHistogram(histR, histG, histB, histMax);
                hist.setSdrOnly(false);
                break;
            case M_GAIN:
                if (rv != null) {
                    rv.setGainEnabled(false);
                    rv.setPlainBitmap(gainVis);
                } else {
                    imageView.setImageBitmap(gainVis);
                }
                showHdrIfPossible(false);
                hist.setHistogram(histR, histG, histB, histMax);
                hist.setSdrOnly(false);
                break;
            default:
                if (rv != null) {
                    rv.setPlainBitmap(null);
                    rv.setGainEnabled(false);
                } else {
                    base.setGainmap(null);
                    imageView.setImageBitmap(base);
                    imageView.invalidate();
                }
                // an HDR base (PQ/HLG AVIF) *is* the HDR rendition: "Base"
                // shows it at its own absolute luminance, not tone-mapped
                // down to SDR, so it keeps the HDR window and the EV axis.
                // The histogram still has to come from the base pixels:
                // when a gain map rides along, uHDR and Base differ and so
                // do their distributions.
                showHdrIfPossible(hdrBase);
                hist.setHistogram(histSR, histSG, histSB, histSMax);
                hist.setSdrOnly(!hdrBase);
                break;
        }
        mode = m;
        // re-apply the fit-center base matrix so the new bitmap is
        // scaled correctly before any zoom/pan
        if (zoomHandler != null) {
            zoomHandler.reset();
        }
        updateButtons();
        updateInfo();
        Log.i(TAG, "mode=" + (m == M_HDR ? "uHDR" : m == M_GAIN ? "gain" : "base")
                + " hdrWindow=" + (getWindow().getAttributes().getColorMode()
                        == ActivityInfo.COLOR_MODE_HDR)
                + " hist=" + (m == M_BASE ? "base" : "uhdr")
                + " peak=" + (m == M_BASE ? histSMax : histMax));
    }

    /**
     * The window must opt into HDR colour mode for the system to apply
     * gainmaps with full dynamic range (Android 14+ Ultra HDR display).
     */
    private void showHdrIfPossible(boolean hdr) {
        if (hdr) {
            getWindow().setColorMode(ActivityInfo.COLOR_MODE_HDR);
        } else {
            // wide color gamut + HDR in one mode: Android 14 reports
            // COLOR_MODE_HDR which also carries wide-gamut compositing
            int mode = ActivityInfo.COLOR_MODE_DEFAULT;
            if (isWideGamutDisplay()) {
                mode = ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT;
            }
            getWindow().setColorMode(mode);
        }
    }

    private boolean isWideGamutDisplay() {
        try {
            return getWindow().isWideColorGamut();
        } catch (Throwable t) {
            return false;
        }
    }

    private void updateInfo() {
        if (base == null && !regionActive) {
            info.setText("选择一张照片");
            return;
        }
        StringBuilder sb = new StringBuilder();
        if (base != null) {
            sb.append(base.getWidth()).append('×').append(base.getHeight());
        } else {
            RegionImageView rv = (RegionImageView) imageView;
            sb.append(rv.getDisplayWidth()).append('×')
                    .append(rv.getDisplayHeight());
        }
        if (srcName.length() > 0) {
            sb.append(" · ").append(srcName);
        }
        sb.append(" · ").append(srcColorSpace);
        if (gainmap != null) {
            sb.append(" · Ultra HDR ✓");
            if (gainVis != null) {
                int gw = gainRawW > 0 ? gainRawW : gainVis.getWidth();
                int gh = gainRawH > 0 ? gainRawH : gainVis.getHeight();
                sb.append(" · 增益图 ").append(gw)
                        .append('×').append(gh);
                if (gainCfg != null) {
                    sb.append(' ').append(gainCfg);
                }
            }
        } else if (hdrBase) {
            // PQ/HLG base: no gain map, the base itself is the HDR
            // rendition and its codes are absolute light
            sb.append(" · HDR ✓ ").append(Hdr.name(baseTransfer));
            if (avifInfo != null) {
                sb.append('/').append(avifInfo.primariesName());
                if (avifInfo.depth > 0) {
                    sb.append(' ').append(avifInfo.depth).append("bit");
                }
            }
            if (baseTransfer == Hdr.HLG) {
                // HLG carries no metadata: the code->light relation is
                // only fixed once a system peak is assumed, and BT.2100
                // nominates 1000 nit
                sb.append(" · 按 BT.2100 ").append((int) Hdr.HLG_NOMINAL_NIT)
                        .append(" nit 解释");
            }
            if (peakNit >= 1f) {
                sb.append(String.format(Locale.ROOT, " · Base 峰值 %.0f nit", peakNit));
            }
        } else {
            sb.append(" · 无 gainmap（SDR）");
        }
        if (hasMpf) {
            sb.append(" · MPF ✓");
        }
        if (hasIso) {
            sb.append(" · ISO21496 ✓");
        }
        if (hasHdrgm) {
            sb.append(" · hdrgm ✓");
        }
        if (mode == M_HDR) {
            sb.append("  [完整 uHDR]");
        } else if (mode == M_GAIN) {
            sb.append("  [增益图]");
        } else {
            sb.append("  [Base]");
        }
        info.setText(sb.toString());
    }

    // -------------------------------------------------------------- loading
    private void loadUri(Uri uri) {
        if (uri == null) {
            return;
        }
        srcUri = uri;
        info.setText("加载中…");
        POOL.execute(() -> {
            try {
                byte[] bytes = readUri(uri);
                String name = queryName(uri);

                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
                if (o.outWidth <= 0 || o.outHeight <= 0) {
                    // JPEG XL has no decoder on Android: say so instead of
                    // the generic "unrecognised" message.
                    if (Jxl.isJxl(bytes)) {
                        Log.i(TAG, "jxl unsupported gainmap=" + Jxl.hasGainMap(bytes)
                                + " size=" + bytes.length);
                        throw new IllegalStateException(Jxl.unsupported(bytes));
                    }
                    throw new IllegalStateException("无法识别的图像");
                }
                int sample = 1;
                // decode at (nearly) full resolution so pinch-zoom past
                // 1x stays sharp; cap only absurd sizes to protect the heap
                int maxDim = Math.max(o.outWidth, o.outHeight);
                int cap = 8192;   // 8K
                while (maxDim / (sample * 2) >= cap) {
                    sample *= 2;
                }
                o.inJustDecodeBounds = false;
                o.inSampleSize = sample;
                // AVIF/HEIF: the container states the transfer, which is
                // what separates "HDR base" (PQ/HLG) from "SDR base + gain
                // map". JPEG has no such thing, so this stays null there.
                avifInfo = Avif.parse(bytes);
                int fileTransfer = avifInfo != null && avifInfo.isHdr()
                        ? Hdr.ofTransfer(avifInfo.transfer) : Hdr.SDR;
                // preserve the embedded colour space (Display P3 etc.) so
                // wide-gamut images are not clipped to sRGB
                android.graphics.ColorSpace cs = detectColorSpace(bytes);
                if (cs == null && fileTransfer != Hdr.SDR) {
                    cs = hdrColorSpace(fileTransfer);
                }
                if (cs != null) {
                    o.inPreferredColorSpace = cs;
                }
                // >8-bit HDR base: keep the low bits instead of letting the
                // 8888 conversion truncate them (codesOf reads half floats)
                if (fileTransfer != Hdr.SDR && avifInfo.depth > 8) {
                    o.inPreferredConfig = Bitmap.Config.RGBA_F16;
                }
                // huge photos bypass the full decode entirely: holding
                // the bitmap plus the histogram pixel array would need
                // hundreds of MB — the region path streams instead.
                // BitmapRegionDecoder has no AVIF support, so containers
                // always take the sampled full decode.
                boolean regionCapable = avifInfo == null;
                if (regionCapable && (maxDim > 8192
                        || (long) o.outWidth * o.outHeight > 30_000_000L)) {
                    loadRegion(bytes, name, o, maxDim, cs);
                    return;
                }
                Bitmap bm = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
                if (bm == null) {
                    throw new IllegalStateException("解码失败");
                }
                srcColorSpace = (bm.getColorSpace() != null)
                        ? bm.getColorSpace().getName() : "sRGB";

                // settle the base transfer: the container is authoritative,
                // the decoded bitmap's colour space is the fallback. If the
                // platform dropped a PQ/HLG tag, re-tag the bitmap so the
                // window composites (and tone maps) the codes correctly.
                int bmTransfer = transferOf(bm.getColorSpace());
                baseTransfer = fileTransfer != Hdr.SDR ? fileTransfer : bmTransfer;
                hdrBase = baseTransfer != Hdr.SDR;
                // only re-tag when the platform clearly dropped the HDR
                // transfer (untagged or plain sRGB); anything else already
                // carries the right meaning
                boolean untagged = bm.getColorSpace() == null
                        || bm.getColorSpace().isSrgb();
                if (hdrBase && bmTransfer != baseTransfer && untagged) {
                    android.graphics.ColorSpace want = hdrColorSpace(baseTransfer);
                    if (want != null) {
                        try {
                            bm.setColorSpace(want);
                        } catch (Throwable ignored) {
                        }
                    }
                }
                Log.i(TAG, "base " + (avifInfo == null ? "jpeg" : avifInfo.describe())
                        + " cfg=" + bm.getConfig()
                        + " cs=" + (bm.getColorSpace() == null
                                ? "null" : bm.getColorSpace().getName())
                        + " fileTransfer=" + Hdr.name(fileTransfer)
                        + " bmTransfer=" + Hdr.name(bmTransfer)
                        + " hdrBase=" + hdrBase);

                // gain map: auto-attached by BitmapFactory for Ultra HDR
                // JPEGs, with a manual fallback for exotic carriers
                Gainmap gm = bm.getGainmap();
                if (gm == null) {
                    attachGainmap(bm, bytes);
                    gm = bm.getGainmap();
                }

                // EXIF orientation: rotate the base and the gain map
                // contents together so HDR highlights stay aligned
                int orient = orientationOf(bytes);
                if (orient != 1 && orient != 0) {
                    if (bm.getGainmap() != null) {
                        bm.setGainmap(null);
                    }
                    Bitmap rot = rotateFor(bm, orient);
                    if (rot != null && rot != bm) {
                        if (gm != null) {
                            Bitmap rgc = rotateFor(gm.getGainmapContents(), orient);
                            if (rgc != null && rgc != gm.getGainmapContents()) {
                                gm = rebuildGainmap(gm, rgc);
                            }
                        }
                        bm.recycle();
                        bm = rot;
                        if (gm != null) {
                            bm.setGainmap(gm);
                        } else {
                            attachGainmap(bm, bytes);
                            gm = bm.getGainmap();
                        }
                    }
                }

                // gain map visualization: colour kept for three-channel
                // maps, only single-channel (ALPHA_8) becomes grey
                Bitmap gainVis = null;
                String cfg = null;
                if (gm != null && gm.getGainmapContents() != null) {
                    Bitmap gc = gm.getGainmapContents();
                    cfg = String.valueOf(gc.getConfig());
                    if (Math.max(gc.getWidth(), gc.getHeight()) > VIEW_MAX) {
                        float k = VIEW_MAX
                                / (float) Math.max(gc.getWidth(), gc.getHeight());
                        Bitmap sc = Bitmap.createScaledBitmap(gc,
                                Math.max(1, Math.round(gc.getWidth() * k)),
                                Math.max(1, Math.round(gc.getHeight() * k)), true);
                        if (sc != null) {
                            gc = sc;
                        }
                    }
                    gainVis = toVisible(gc);
                }
                float[] stats = gainVis != null ? statsOf(gainVis) : null;

                Jpeg.Parsed p = Jpeg.parse(bytes);
                boolean mpf = Jpeg.findMpf(p.segs) != null;
                boolean iso = Jpeg.findIso(p.segs) != null;
                boolean hdrgm = false;
                for (Jpeg.Seg s : p.segs) {
                    if (Jpeg.isHdrgmXmp(s)) {
                        hdrgm = true;
                        break;
                    }
                }

                int w = bm.getWidth();
                int h = bm.getHeight();
                int[] px = codesOf(bm);
                float[] toV = Hdr.lut(baseTransfer, Hdr.HLG_NOMINAL_NIT);
                int[] hr = new int[256];
                int[] hg = new int[256];
                int[] hb = new int[256];
                int hmax = evHist(px, w, h, gm, toV, hr, hg, hb, hdrBase);
                // Base histogram: the raw base pixels, independent of the
                // gain map — this is what the Base view actually shows
                int[] sr = new int[256];
                int[] sg = new int[256];
                int[] sb = new int[256];
                int smax = sdrHist(px, w, h, toV, sr, sg, sb, hdrBase);
                if (hdrBase && gm == null) {
                    // no gain map: the base already is the HDR rendition,
                    // so both views share one histogram
                    System.arraycopy(hr, 0, sr, 0, 256);
                    System.arraycopy(hg, 0, sg, 0, 256);
                    System.arraycopy(hb, 0, sb, 0, 256);
                    smax = hmax;
                }
                if (hdrBase) {
                    // the codes *are* absolute light, so the peak is read
                    // straight off the brightest code — no bin rounding
                    int mn = 255;
                    int mx = 0;
                    for (int c : px) {
                        int cr = (c >> 16) & 0xFF;
                        int cg = (c >> 8) & 0xFF;
                        int cb = c & 0xFF;
                        mn = Math.min(mn, Math.min(cr, Math.min(cg, cb)));
                        mx = Math.max(mx, Math.max(cr, Math.max(cg, cb)));
                    }
                    peakNit = Hdr.nits(mx / 255f, baseTransfer);
                    Log.i(TAG, "hdrbase codes " + mn + ".." + mx
                            + " = " + Hdr.nits(mn / 255f, baseTransfer)
                            + ".." + peakNit + " nit"
                            + " (hlgNominal=" + Hdr.HLG_NOMINAL_NIT
                            + " panelPeak=" + hlgPeakNit() + ")");
                } else {
                    peakNit = 0f;
                }

                Log.i(TAG, "span base " + histSpan(sr, sg, sb, hdrBase)
                        + "| uhdr " + histSpan(hr, hg, hb, hdrBase));

                final String fExif = exifOf(bytes);
                final Bitmap fBm = bm;
                final Gainmap fGm = gm;
                final Bitmap fGain = gainVis;
                final String fCfg = cfg;
                final float[] fStats = stats;
                final int[] fHr = hr;
                final int[] fHg = hg;
                final int[] fHb = hb;
                final int fMax = hmax;
                final boolean fHdrgm = hdrgm;
                final int[] fSr = sr;
                final int[] fSg = sg;
                final int[] fSb = sb;
                final int fSmax = smax;
                runOnUiThread(() -> applyLoaded(fBm, fGm, fGain, fCfg, fStats,
                        mpf, iso, fHdrgm, name, fHr, fHg, fHb, fMax, fExif,
                        fSr, fSg, fSb, fSmax));
            } catch (Exception e) {
                Log.i(TAG, "load failed: " + e);
                runOnUiThread(() -> {
                    info.setText("打开失败：" + e.getMessage());
                    empty.setVisibility(View.VISIBLE);
                });
            }
        });
    }

    /**
     * Region path for photos too large to hold in memory. Runs on the
     * decode pool: a ~1024px template decode supplies histograms, gain
     * map metadata and the gain view; the BitmapRegionDecoder created
     * here streams only the visible rectangle later, on the UI thread.
     */
    private void loadRegion(byte[] bytes, String name,
            BitmapFactory.Options ob, int maxDim,
            android.graphics.ColorSpace cs) throws Exception {
        long t0 = android.os.SystemClock.uptimeMillis();
        // template decode: histograms / metadata / gain view
        BitmapFactory.Options to = new BitmapFactory.Options();
        int ts = 1;
        while (maxDim / (ts * 2) >= 1024) {
            ts *= 2;
        }
        to.inSampleSize = ts;
        if (cs != null) {
            to.inPreferredColorSpace = cs;
        }
        Bitmap tmpl = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, to);
        if (tmpl == null) {
            throw new IllegalStateException("解码失败");
        }
        srcColorSpace = (tmpl.getColorSpace() != null)
                ? tmpl.getColorSpace().getName() : "sRGB";

        // settle the base transfer for *this* file. The region path never
        // handles AVIF, so the decoded colour space decides. Skipping this
        // leaves the previous file's HDR flag in place, which then switches
        // the histogram to the absolute axis and forces the HDR window on
        // for an ordinary SDR photo.
        baseTransfer = transferOf(tmpl.getColorSpace());
        hdrBase = baseTransfer != Hdr.SDR;

        Gainmap gm = tmpl.getGainmap();
        if (gm == null) {
            attachGainmap(tmpl, bytes);
            gm = tmpl.getGainmap();
        }

        // EXIF orientation on the template so the gain view is upright
        int orient = orientationOf(bytes);
        if (orient != 1 && orient != 0) {
            if (tmpl.getGainmap() != null) {
                tmpl.setGainmap(null);
            }
            Bitmap rot = rotateFor(tmpl, orient);
            if (rot != null && rot != tmpl) {
                if (gm != null) {
                    Bitmap rgc = rotateFor(gm.getGainmapContents(), orient);
                    if (rgc != null && rgc != gm.getGainmapContents()) {
                        gm = rebuildGainmap(gm, rgc);
                    }
                }
                tmpl.recycle();
                tmpl = rot;
                if (gm != null) {
                    tmpl.setGainmap(gm);
                } else {
                    attachGainmap(tmpl, bytes);
                    gm = tmpl.getGainmap();
                }
            }
        }

        // gain view + stats, same presentation as the full path
        Bitmap gainVis = null;
        String cfg = null;
        if (gm != null && gm.getGainmapContents() != null) {
            Bitmap gc = gm.getGainmapContents();
            cfg = String.valueOf(gc.getConfig());
            if (Math.max(gc.getWidth(), gc.getHeight()) > VIEW_MAX) {
                float k = VIEW_MAX
                        / (float) Math.max(gc.getWidth(), gc.getHeight());
                Bitmap sc = Bitmap.createScaledBitmap(gc,
                        Math.max(1, Math.round(gc.getWidth() * k)),
                        Math.max(1, Math.round(gc.getHeight() * k)), true);
                if (sc != null) {
                    gc = sc;
                }
            }
            gainVis = toVisible(gc);
        }
        float[] stats = gainVis != null ? statsOf(gainVis) : null;

        Jpeg.Parsed p = Jpeg.parse(bytes);
        boolean mpf = Jpeg.findMpf(p.segs) != null;
        boolean iso = Jpeg.findIso(p.segs) != null;
        boolean hdrgm = false;
        for (Jpeg.Seg s : p.segs) {
            if (Jpeg.isHdrgmXmp(s)) {
                hdrgm = true;
                break;
            }
        }

        // histograms from the template: statistically identical to the
        // full-resolution computation, a fraction of the memory
        int w = tmpl.getWidth();
        int h = tmpl.getHeight();
        int[] px = codesOf(tmpl);
        float[] toV = Hdr.lut(baseTransfer, Hdr.HLG_NOMINAL_NIT);
        int[] hr = new int[256];
        int[] hg = new int[256];
        int[] hb = new int[256];
        int hmax = evHist(px, w, h, gm, toV, hr, hg, hb, hdrBase);
        int[] sr = new int[256];
        int[] sg = new int[256];
        int[] sb = new int[256];
        int smax = sdrHist(px, w, h, toV, sr, sg, sb, hdrBase);
        peakNit = hdrBase ? maxNit(px, baseTransfer) : 0f;
        Log.i(TAG, "region base transfer=" + Hdr.name(baseTransfer)
                + " hdrBase=" + hdrBase + " cs=" + srcColorSpace);

        // decoders for the real pixels
        android.graphics.BitmapRegionDecoder dec =
                android.graphics.BitmapRegionDecoder.newInstance(
                        new ByteArrayInputStream(bytes), false);
        if (dec == null) {
            throw new IllegalStateException("区域解码器初始化失败");
        }
        android.graphics.BitmapRegionDecoder gainDec = null;
        int gw = 0;
        int gh = 0;
        int[] range = findGainmapRange(bytes, p);
        if (range != null) {
            try {
                gainDec = android.graphics.BitmapRegionDecoder.newInstance(
                        new ByteArrayInputStream(bytes, range[0],
                                range[1] - range[0]), false);
            } catch (Throwable ignored) {
            }
            if (gainDec != null) {
                BitmapFactory.Options gb = new BitmapFactory.Options();
                gb.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(bytes, range[0],
                        range[1] - range[0], gb);
                gw = gb.outWidth;
                gh = gb.outHeight;
            }
        }

        BitmapFactory.Options ro = new BitmapFactory.Options();
        if (cs != null) {
            ro.inPreferredColorSpace = cs;
        }

        // upright display dimensions (EXIF 5-8 swap width/height)
        int dw = ob.outWidth;
        int dh = ob.outHeight;
        if (orient >= 5 && orient <= 8) {
            int swap = dw;
            dw = dh;
            dh = swap;
        }

        final String fExif = exifOf(bytes);
        final android.graphics.BitmapRegionDecoder fDec = dec;
        final android.graphics.BitmapRegionDecoder fGainDec = gainDec;
        final int fGw = gw;
        final int fGh = gh;
        final int fDw = dw;
        final int fDh = dh;
        final Gainmap fGm = gm;
        final Bitmap fGain = gainVis;
        final String fCfg = cfg;
        final float[] fStats = stats;
        final int[] fHr = hr;
        final int[] fHg = hg;
        final int[] fHb = hb;
        final int fHmax = hmax;
        final int[] fSr = sr;
        final int[] fSg = sg;
        final int[] fSb = sb;
        final int fSmax = smax;
        final boolean fHdrgm = hdrgm;
        final BitmapFactory.Options fRo = ro;
        Log.i(TAG, "region prepared in "
                + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
        runOnUiThread(() -> applyRegionLoaded(fDec, fGainDec,
                ob.outWidth, ob.outHeight, fGw, fGh, orient, fGm, fDw, fDh,
                fGain, fCfg, fStats, mpf, iso, fHdrgm, name,
                fHr, fHg, fHb, fHmax, fExif, fSr, fSg, fSb, fSmax, fRo));
    }

    private void applyRegionLoaded(android.graphics.BitmapRegionDecoder dec,
            android.graphics.BitmapRegionDecoder gainDec,
            int rawW, int rawH, int gw, int gh, int orient, Gainmap gm,
            int dw, int dh, Bitmap gain, String cfg, float[] stats,
            boolean mpf, boolean iso, boolean hdrgm, String name,
            int[] hr, int[] hg, int[] hb, int hmax, String exif,
            int[] sr, int[] sg, int[] sb, int smax,
            BitmapFactory.Options ro) {
        Bitmap oldBase = base;
        Bitmap oldGain = gainVis;
        RegionImageView rv = (RegionImageView) imageView;

        base = null;                // region path holds no full bitmap
        regionActive = true;
        gainRawW = gw;
        gainRawH = gh;
        gainmap = gm;
        gainVis = gain;
        gainCfg = cfg;
        gainStats = stats;
        hasMpf = mpf;
        hasIso = iso;
        hasHdrgm = hdrgm;
        srcName = name == null ? "" : name;
        histR = hr;
        histG = hg;
        histB = hb;
        histMax = hmax;
        histSR = sr;
        histSG = sg;
        histSB = sb;
        histSMax = smax;

        rv.setRegionSource(dec, gainDec, rawW, rawH, gw, gh, orient, gm, ro);

        empty.setVisibility(View.GONE);
        hist.setExif(exif);

        int want = pendingMode >= 0 ? pendingMode : (gm != null ? M_HDR : M_BASE);
        pendingMode = -1;
        setMode(want);

        if (oldBase != null) {
            oldBase.recycle();
        }
        if (oldGain != null && oldGain != gainVis) {
            oldGain.recycle();
        }

        Log.i(TAG, "loaded REGION " + rawW + "x" + rawH
                + " gainmap=" + (gm != null) + " gainCfg=" + cfg
                + " mpf=" + mpf + " iso=" + iso + " hdrgm=" + hdrgm);
    }

    private void applyLoaded(Bitmap bm, Gainmap gm, Bitmap gain, String cfg,
            float[] stats, boolean mpf, boolean iso, boolean hdrgm, String name,
            int[] hr, int[] hg, int[] hb, int hmax, String exif,
            int[] sr, int[] sg, int[] sb, int smax) {
        Bitmap oldBase = base;
        Bitmap oldGain = gainVis;

        if (regionActive) {
            // leaving the region path: release decoders + cached pixels
            ((RegionImageView) imageView).clearSource();
            regionActive = false;
            gainRawW = -1;
            gainRawH = -1;
        }

        base = bm;
        gainmap = gm;
        gainVis = gain;
        gainCfg = cfg;
        gainStats = stats;
        hasMpf = mpf;
        hasIso = iso;
        hasHdrgm = hdrgm;
        srcName = name == null ? "" : name;
        histR = hr;
        histG = hg;
        histB = hb;
        histMax = hmax;
        histSR = sr;
        histSG = sg;
        histSB = sb;
        histSMax = smax;

        empty.setVisibility(View.GONE);
        hist.setExif(exif);

        int want = pendingMode >= 0 ? pendingMode : (gm != null ? M_HDR : M_BASE);
        pendingMode = -1;
        setMode(want);

        if (oldBase != null && oldBase != base) {
            oldBase.recycle();
        }
        if (oldGain != null && oldGain != gainVis) {
            oldGain.recycle();
        }

        Log.i(TAG, "loaded " + name + " " + bm.getWidth() + "x" + bm.getHeight()
                + " gainmap=" + (gm != null) + " gainCfg=" + cfg
                + " mpf=" + mpf + " iso=" + iso + " hdrgm=" + hdrgm);
    }

    /**
     * Bin the composed uHDR rendering into the EV histogram. Per
     * channel: v = (srgb2lin(base) + epsSdr) * exp(mix(ln rmin,
     * ln rmax, gain^gamma)) - epsHdr — Skia's gainmap shader with
     * W=1 (full HDR display). Non-positive v piles into bin 0, so
     * all-black lands on the left edge. Returns the shared peak.
     */
    /**
     * Histogram of the raw SDR pixels — exactly what the Base view
     * displays. Same axis as evHist (enc of the linear light value),
     * but without any gain map composition.
     */
    private static int sdrHist(int[] px, int bw, int bh, float[] toV,
            int[] hr, int[] hg, int[] hb, boolean logAxis) {
        int peak = 1;
        for (int y = 0; y < bh; y++) {
            int row = y * bw;
            for (int x = 0; x < bw; x++) {
                int c = px[row + x];
                if (logAxis) {
                    splatEv(hr, toV[(c >> 16) & 0xFF]);
                    splatEv(hg, toV[(c >> 8) & 0xFF]);
                    splatEv(hb, toV[c & 0xFF]);
                } else {
                    splat(hr, toV[(c >> 16) & 0xFF]);
                    splat(hg, toV[(c >> 8) & 0xFF]);
                    splat(hb, toV[c & 0xFF]);
                }
            }
        }
        for (int i = 0; i < 256; i++) {
            peak = Math.max(peak, Math.max(hr[i], Math.max(hg[i], hb[i])));
        }
        return peak;
    }

    private static int evHist(int[] px, int bw, int bh, Gainmap gm,
            float[] toV, int[] hr, int[] hg, int[] hb, boolean logAxis) {
        float[] rmin = null;
        float[] rmax = null;
        float[] gam = null;
        float[] epsS = null;
        float[] epsH = null;
        Bitmap gc = null;
        if (gm != null) {
            try {
                rmin = gm.getRatioMin();
                rmax = gm.getRatioMax();
                gam = gm.getGamma();
                epsS = gm.getEpsilonSdr();
                epsH = gm.getEpsilonHdr();
                gc = gm.getGainmapContents();
                if (rmin == null || rmax == null || gam == null
                        || epsS == null || epsH == null || gc == null) {
                    rmin = null;
                }
            } catch (Throwable t) {
                rmin = null;
            }
        }

        int[] gpx = null;
        int gw = 0;
        int gh = 0;
        boolean alphaOnly = false;
        if (rmin != null) {
            gw = gc.getWidth();
            gh = gc.getHeight();
            gpx = new int[gw * gh];
            gc.getPixels(gpx, 0, gw, 0, 0, gw, gh);
            alphaOnly = gc.getConfig() == Bitmap.Config.ALPHA_8;
        }

        // exp(mix(ln rmin, ln rmax, (g/255)^gamma)) per channel/code
        float[][] expL = new float[3][256];
        if (gpx != null) {
            for (int c = 0; c < 3; c++) {
                float a = (float) Math.log(Math.max(rmin[c], 1e-6f));
                float b = (float) Math.log(Math.max(rmax[c], 1e-6f));
                float g0 = gam[c];
                for (int i = 0; i < 256; i++) {
                    float t = g0 == 1f ? i / 255f
                            : (float) Math.pow(i / 255f, g0);
                    expL[c][i] = (float) Math.exp(a + (b - a) * t);
                }
            }
        }

        int peak = 1;
        for (int y = 0; y < bh; y++) {
            int grow = (gh > 0
                    ? Math.min(gh - 1, (int) ((long) y * gh / bh)) : 0) * gw;
            int row = y * bw;
            for (int x = 0; x < bw; x++) {
                int c = px[row + x];
                float vr;
                float vg;
                float vb;
                if (gpx == null) {
                    vr = toV[(c >> 16) & 0xFF];
                    vg = toV[(c >> 8) & 0xFF];
                    vb = toV[c & 0xFF];
                } else {
                    int gx = Math.min(gw - 1, (int) ((long) x * gw / bw));
                    int g = gpx[grow + gx];
                    int gr;
                    int gg;
                    int gb;
                    if (alphaOnly) {
                        gr = gg = gb = (g >>> 24) & 0xFF;
                    } else {
                        gr = (g >> 16) & 0xFF;
                        gg = (g >> 8) & 0xFF;
                        gb = g & 0xFF;
                    }
                    vr = (toV[(c >> 16) & 0xFF] + epsS[0])
                            * expL[0][gr] - epsH[0];
                    vg = (toV[(c >> 8) & 0xFF] + epsS[1])
                            * expL[1][gg] - epsH[1];
                    vb = (toV[c & 0xFF] + epsS[2])
                            * expL[2][gb] - epsH[2];
                }
                if (logAxis) {
                    splatEv(hr, vr);
                    splatEv(hg, vg);
                    splatEv(hb, vb);
                } else {
                    splat(hr, vr);
                    splat(hg, vg);
                    splat(hb, vb);
                }
            }
        }

        long total = (long) bw * bh * SPLAT_W;
        long acc = 0;
        int p50 = 0;
        int p90 = 0;
        for (int i = 0; i < HistogramView.BINS; i++) {
            acc += hr[i];
            peak = Math.max(peak, Math.max(hr[i], Math.max(hg[i], hb[i])));
            if (p50 == 0 && acc * 2 >= total) {
                    p50 = i;
            }
            if (p90 == 0 && acc * 10 >= total * 9L) {
                    p90 = i;
            }
        }
        StringBuilder dbg = new StringBuilder("evhist gm=")
                    .append(gpx != null);
        if (gpx != null) {
            dbg.append(' ').append(gc.getConfig()).append(' ')
                        .append(gw).append('x').append(gh)
                        .append(" rmin=").append(Arrays.toString(rmin))
                        .append(" rmax=").append(Arrays.toString(rmax))
                        .append(" gam=").append(Arrays.toString(gam))
                        .append(" epsS=").append(Arrays.toString(epsS))
                        .append(" epsH=").append(Arrays.toString(epsH));
        }
        Log.i(TAG, dbg.toString());
        return peak;
    }

    /** Percentile bin → luminance, for diagnosing axis placement. */
    private static String histSpan(int[] r, int[] g, int[] b, boolean logAxis) {
        long tot = 0;
        for (int i = 0; i < 256; i++) {
            tot += r[i] + g[i] + b[i];
        }
        if (tot == 0) {
            return "empty";
        }
        StringBuilder sb = new StringBuilder();
        int[] marks = {2, 50, 98};
        int mi = 0;
        long acc = 0;
        int last = 0;
        for (int i = 0; i < 256; i++) {
            long n = r[i] + g[i] + b[i];
            acc += n;
            if (n > 0) {
                last = i;
            }
            while (mi < marks.length && acc * 100 >= tot * marks[mi]) {
                sb.append('p').append(marks[mi]).append('=')
                        .append(binNit(i, logAxis)).append(' ');
                mi++;
            }
        }
        return sb.append("max=").append(binNit(last, logAxis)).toString();
    }

    private static String binNit(int bin, boolean logAxis) {
        if (!logAxis) {
            return String.valueOf(bin);
        }
        float ev = HistogramView.LOG_LO_EV
                + (bin + 0.5f) / HistogramView.BINS
                * (HistogramView.LOG_HI_EV - HistogramView.LOG_LO_EV);
        return String.format(Locale.ROOT, "%.0f",
                203.0 * Math.pow(2, ev));
    }

    /** Splat weight per pixel: counts are stored scaled by SPLAT_W. */
    private static final int SPLAT_W = 64;

    /**
     * Place v on the sRGB_Log axis with linear interpolation between the
     * two neighbouring bins (fractional binning keeps uniformly
     * distributed inputs perfectly flat without any smoothing).
     */
    private static void splat(int[] h, float v) {
        splatF(h, HistogramView.enc(v) * HistogramView.BINS);
    }

    /** Uniform log2 axis: bin by EV = log2(relative linear light). */
    private static void splatEv(int[] h, float v) {
        splatF(h, v > 0f
                ? HistogramView.logBin((float) (Math.log(v) / Math.log(2)))
                : 0f);
    }

    private static void splatF(int[] h, float f) {
        if (!(f > 0f)) {
            h[0] += SPLAT_W;
            return;
        }
        int i = (int) f;
        if (i >= HistogramView.BINS - 1) {
            h[HistogramView.BINS - 1] += SPLAT_W;
            return;
        }
        int w = (int) ((f - i) * SPLAT_W + 0.5f);
        if (w <= 0) {
            h[i] += SPLAT_W;
        } else if (w >= SPLAT_W) {
            h[i + 1] += SPLAT_W;
        } else {
            h[i] += SPLAT_W - w;
            h[i + 1] += w;
        }
    }

    /** Compact "ISO / focal / aperture / shutter" line for the histogram. */
    private static String exifOf(byte[] bytes) {
        try {
            ExifInterface ex = new ExifInterface(new ByteArrayInputStream(bytes));
            StringBuilder sb = new StringBuilder();
            int iso = ex.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 0);
            if (iso > 0) {
                sb.append("ISO ").append(iso);
            }
            double fl = ex.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, -1);
            if (fl > 0) {
                sep(sb).append(String.format(Locale.ROOT, "%.1fmm", fl));
            }
            double fn = ex.getAttributeDouble("FNumber", -1);
            if (fn > 0) {
                sep(sb).append(String.format(Locale.ROOT, "f/%.1f", fn));
            }
            double et = ex.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, -1);
            if (et > 0) {
                sep(sb);
                if (et >= 1) {
                    sb.append(String.format(Locale.ROOT, "%.1fs", et));
                } else {
                    sb.append(String.format(Locale.ROOT, "1/%ds",
                            Math.max(1, Math.round(1.0 / et))));
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static StringBuilder sep(StringBuilder sb) {
        if (sb.length() > 0) {
            sb.append(" · ");
        }
        return sb;
    }

    /**
     * Display headroom above the SDR reference white, in EV clamped
     * to [0, 4]. Peak luminance comes from the display's HDR
     * capabilities; the baseline is the BT.2408 reference white of
     * 203 nits (this tablet: 1000 -> 2.30 EV).
     */
    private float displayCapacityEv() {
        try {
            android.view.Display d = getDisplay();
            android.view.Display.HdrCapabilities hc =
                    d == null ? null : d.getHdrCapabilities();
            float peak = hc == null ? 0f : hc.getDesiredMaxLuminance();
            if (peak <= 1f) {
                return 0f;
            }
            float ev = (float) (Math.log(peak / 203.0) / Math.log(2.0));
            return Math.max(0f, Math.min(4f, ev));
        } catch (Throwable t) {
            return 0f;
        }
    }

    // -------------------------------------------------------------- helpers
    /**
     * Is the bitmap tagged with one of the HDR_BT2020 colour spaces?
     * Compared by value against the named spaces, because ColorSpace has
     * no public accessor for its transfer function.
     */
    private static int transferOf(android.graphics.ColorSpace cs) {
        if (cs == null) {
            return Hdr.SDR;
        }
        try {
            for (int t : new int[]{Hdr.PQ, Hdr.HLG}) {
                android.graphics.ColorSpace ref = hdrColorSpace(t);
                if (ref != null && ref.equals(cs)) {
                    return t;
                }
            }
        } catch (Throwable ignored) {
        }
        return Hdr.SDR;
    }

    /** BT.2020 PQ / HLG colour space, or null when the platform lacks it. */
    private static android.graphics.ColorSpace hdrColorSpace(int transfer) {
        if (Build.VERSION.SDK_INT < 34) {
            return null;
        }
        try {
            return android.graphics.ColorSpace.get(transfer == Hdr.PQ
                    ? android.graphics.ColorSpace.Named.BT2020_PQ
                    : android.graphics.ColorSpace.Named.BT2020_HLG);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Peak luminance HLG is interpreted against (1000 nit when unknown). */
    private float hlgPeakNit() {
        try {
            android.view.Display d = getDisplay();
            android.view.Display.HdrCapabilities hc =
                    d == null ? null : d.getHdrCapabilities();
            float peak = hc == null ? 0f : hc.getDesiredMaxLuminance();
            if (peak > 1f) {
                return peak;
            }
        } catch (Throwable ignored) {
        }
        return 1000f;
    }

    /**
     * Bitmap to 8-bit codes of the <em>source</em> encoding (PQ/HLG code
     * values, not sRGB). {@code getPixels()} colour-converts into sRGB —
     * an HDR base would come back clipped at white and centred on the
     * 203 nit reference, losing everything above it — so the raw plane is
     * read with {@code copyPixelsToBuffer} instead. RGBA_F16 stores the
     * codes as half floats; ARGB_8888 as one byte each.
     */
    private static int[] codesOf(Bitmap bm) {
        int w = bm.getWidth();
        int h = bm.getHeight();
        int[] px = new int[w * h];
        Bitmap.Config cfg = bm.getConfig();
        if (cfg == Bitmap.Config.RGBA_F16) {
            try {
                ShortBuffer sb = ShortBuffer.allocate(w * h * 4);
                bm.copyPixelsToBuffer(sb);
                sb.rewind();
                for (int i = 0; i < px.length; i++) {
                    int r = code8(half(sb.get(i * 4)));
                    int g = code8(half(sb.get(i * 4 + 1)));
                    int b = code8(half(sb.get(i * 4 + 2)));
                    px[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
                return px;
            } catch (Throwable ignored) {
                // fall back to the 8-bit path below
            }
        }
        if (cfg == Bitmap.Config.ARGB_8888) {
            try {
                int rb = bm.getRowBytes();
                byte[] buf = new byte[rb * h];
                bm.copyPixelsToBuffer(ByteBuffer.wrap(buf));
                for (int y = 0; y < h; y++) {
                    int row = y * w;
                    int base = y * rb;
                    for (int x = 0; x < w; x++) {
                        int i = base + x * 4;
                        px[row + x] = 0xFF000000
                                | ((buf[i] & 0xFF) << 16)
                                | ((buf[i + 1] & 0xFF) << 8)
                                | (buf[i + 2] & 0xFF);
                    }
                }
                return px;
            } catch (Throwable ignored) {
                // fall back to the (colour converted) 8-bit read
            }
        }
        bm.getPixels(px, 0, w, 0, 0, w, h);
        return px;
    }

    private static int code8(float v) {
        int i = Math.round(v * 255f);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    /** IEEE-754 binary16 to float. */
    private static float half(short bits) {
        int v = bits & 0xFFFF;
        int sign = (v >> 15) & 1;
        int exp = (v >> 10) & 0x1F;
        int man = v & 0x3FF;
        float out;
        if (exp == 0) {
            out = man * 5.9604645e-8f;
        } else if (exp == 31) {
            out = man == 0 ? Float.POSITIVE_INFINITY : Float.NaN;
        } else {
            out = (float) ((1.0 + man / 1024.0) * Math.pow(2.0, exp - 15));
        }
        return sign == 1 ? -out : out;
    }

    /** Brightest code as absolute luminance, for the info line. */
    private static float maxNit(int[] px, int transfer) {
        int mx = 0;
        for (int c : px) {
            int v = Math.max((c >> 16) & 0xFF, Math.max((c >> 8) & 0xFF, c & 0xFF));
            if (v > mx) {
                mx = v;
            }
        }
        return Hdr.nits(mx / 255f, transfer);
    }

    private static Bitmap toVisible(Bitmap gc) {
        if (gc == null) {
            return null;
        }
        if (gc.getConfig() == Bitmap.Config.ALPHA_8) {
            // single-channel gain map: alpha-only bitmap would draw as
            // transparent black — expand to visible grey
            int w = gc.getWidth();
            int h = gc.getHeight();
            ByteBuffer buf = ByteBuffer.allocate(w * h);
            gc.copyPixelsToBuffer(buf);
            buf.rewind();
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            int[] px = new int[w * h];
            for (int i = 0; i < px.length; i++) {
                int v = buf.get(i) & 0xFF;
                px[i] = 0xFF000000 | (v << 16) | (v << 8) | v;
            }
            out.setPixels(px, 0, w, 0, 0, w, h);
            return out;
        }
        return gc;
    }

    /** min / max / mean of luminance, normalised to 0..1. */
    private static float[] statsOf(Bitmap vis) {
        int w = vis.getWidth();
        int h = vis.getHeight();
        int[] px = new int[w * h];
        vis.getPixels(px, 0, w, 0, 0, w, h);
        int min = 255;
        int max = 0;
        long sum = 0;
        for (int c : px) {
            int y = (int) (0.2126f * ((c >> 16) & 0xFF)
                    + 0.7152f * ((c >> 8) & 0xFF)
                    + 0.0722f * (c & 0xFF));
            if (y < min) {
                min = y;
            }
            if (y > max) {
                max = y;
            }
            sum += y;
        }
        return new float[]{min / 255f, max / 255f, sum / (255f * px.length)};
    }

    private int orientationOf(byte[] bytes) {
        try {
            ExifInterface ex = new ExifInterface(new ByteArrayInputStream(bytes));
            return ex.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL);
        } catch (Exception e) {
            return 1;
        }
    }

    /**
     * Detect the embedded ICC colour space so BitmapFactory can decode
     * into it instead of clipping everything to sRGB. Returns null when
     * the image is plain sRGB or the profile cannot be read.
     */
    private android.graphics.ColorSpace detectColorSpace(byte[] bytes) {
        // scan JPEG APP2 ICC_PROFILE chunks for an embedded profile
        try {
            int i = 0;
            while (i < bytes.length - 16) {
                if ((bytes[i] & 0xFF) == 0xFF && (bytes[i + 1] & 0xFF) == 0xE2
                        && (i + 4 + 12 < bytes.length)
                        && bytes[i + 4] == 'I' && bytes[i + 5] == 'C'
                        && bytes[i + 6] == 'C' && bytes[i + 7] == 'P'
                        && bytes[i + 8] == 'R' && bytes[i + 9] == 'O'
                        && bytes[i + 10] == 'F' && bytes[i + 11] == 'I'
                        && bytes[i + 12] == 'L' && bytes[i + 13] == 'E') {
                    // profile size is big-endian at bytes[i+16..19]
                    int size = ((bytes[i + 16] & 0xFF) << 24)
                            | ((bytes[i + 17] & 0xFF) << 16)
                            | ((bytes[i + 18] & 0xFF) << 8)
                            | (bytes[i + 19] & 0xFF);
                    int start = i + 16; // include the size header
                    if (size > 0 && start + size <= bytes.length) {
                        byte[] icc = new byte[size];
                        System.arraycopy(bytes, start, icc, 0, size);
                        // ICC profile description tag is at offset 16+ (after
                        // 4-byte size, 4-byte cmm, 4-byte version, 4-byte class)
                        // desc tag starts with 'desc' at offset 128 typically
                        String desc = readIccDescription(icc);
                        android.graphics.ColorSpace cs = null;
                        if (desc != null) {
                            if (desc.contains("P3") || desc.contains("p3")) {
                                cs = android.graphics.ColorSpace.get(
                                        android.graphics.ColorSpace.Named.DISPLAY_P3);
                            } else if (desc.contains("Adobe")) {
                                cs = android.graphics.ColorSpace.get(
                                        android.graphics.ColorSpace.Named.ADOBE_RGB);
                            } else if (desc.contains("ProPhoto")) {
                                cs = android.graphics.ColorSpace.get(
                                        android.graphics.ColorSpace.Named.PRO_PHOTO_RGB);
                            }
                        }
                        if (cs != null) {
                            return cs;
                        }
                    }
                    return null;
                }
                i++;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Read the ICC profile description (tag 'desc') as a string. */
    private String readIccDescription(byte[] icc) {
        try {
            if (icc.length < 132) return null;
            int tagCount = ((icc[128] & 0xFF) << 24) | ((icc[129] & 0xFF) << 16)
                    | ((icc[130] & 0xFF) << 8) | (icc[131] & 0xFF);
            int off = 132;
            for (int i = 0; i < tagCount && off + 12 <= icc.length; i++) {
                String sig = new String(icc, off, 4, "US-ASCII");
                int to = ((icc[off + 4] & 0xFF) << 24) | ((icc[off + 5] & 0xFF) << 16)
                        | ((icc[off + 6] & 0xFF) << 8) | (icc[off + 7] & 0xFF);
                int tl = ((icc[off + 8] & 0xFF) << 24) | ((icc[off + 9] & 0xFF) << 16)
                        | ((icc[off + 10] & 0xFF) << 8) | (icc[off + 11] & 0xFF);
                if ("desc".equals(sig) && to + 12 <= icc.length && tl > 8) {
                    int slen = ((icc[to + 8] & 0xFF) << 24) | ((icc[to + 9] & 0xFF) << 16)
                            | ((icc[to + 10] & 0xFF) << 8) | (icc[to + 11] & 0xFF);
                    if (slen > 0 && to + 12 + slen <= icc.length) {
                        return new String(icc, to + 12, slen - 1, "US-ASCII");
                    }
                }
                off += 12;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Bitmap rotateFor(Bitmap b, int orientation) {
        if (b == null) {
            return null;
        }
        Matrix m = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                m.setScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_ROTATE_180:
                m.setRotate(180);
                break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                m.setScale(1, -1);
                break;
            case ExifInterface.ORIENTATION_TRANSPOSE:
                m.setRotate(90);
                m.postScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_ROTATE_90:
                m.setRotate(90);
                break;
            case ExifInterface.ORIENTATION_TRANSVERSE:
                m.setRotate(-90);
                m.postScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_ROTATE_270:
                m.setRotate(-90);
                break;
            default:
                return b;
        }
        try {
            Bitmap out = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(),
                    m, true);
            return out != null ? out : b;
        } catch (OutOfMemoryError e) {
            return b;
        }
    }

    /** Copy all HDR metadata onto a Gainmap rebuilt around rotated contents. */
    static Gainmap rebuildGainmap(Gainmap src, Bitmap rotated) {
        Gainmap g = new Gainmap(rotated);
        try {
            float[] v = src.getRatioMin();
            g.setRatioMin(v[0], v[1], v[2]);
            v = src.getRatioMax();
            g.setRatioMax(v[0], v[1], v[2]);
            v = src.getGamma();
            g.setGamma(v[0], v[1], v[2]);
            v = src.getEpsilonSdr();
            g.setEpsilonSdr(v[0], v[1], v[2]);
            v = src.getEpsilonHdr();
            g.setEpsilonHdr(v[0], v[1], v[2]);
            g.setDisplayRatioForFullHdr(src.getDisplayRatioForFullHdr());
            g.setMinDisplayRatioForHdrTransition(
                    src.getMinDisplayRatioForHdrTransition());
        } catch (Throwable ignored) {
        }
        return g;
    }

    /**
     * Ultra HDR JPEGs carry the gain map as a JPEG in the trailer (APP2
     * "GainMap..." or MPF secondary image). Decode only the gain map
     * segment and attach it by hand when BitmapFactory did not.
     */
    private void attachGainmap(Bitmap bm, byte[] data) {
        try {
            Jpeg.Parsed p = Jpeg.parse(data);
            int[] range = findGainmapRange(data, p);
            if (range == null) {
                return;
            }
            Bitmap gain = BitmapFactory.decodeByteArray(data, range[0],
                    range[1] - range[0], new BitmapFactory.Options());
            if (gain == null) {
                return;
            }
            bm.setGainmap(new Gainmap(gain));
        } catch (Throwable ignored) {
        }
    }

    /**
     * Byte range of the embedded gain map JPEG inside the file — the
     * Google "GainMap..." APP2 segment first, the MPF secondary image
     * as fallback.  Returns null when there is none.
     */
    private int[] findGainmapRange(byte[] data, Jpeg.Parsed p) {
        for (Jpeg.Seg s : p.segs) {
            if (s.marker == 0xE2 && s.payload.length >= 10   // APP2
                    && s.payload[2] == 'G' && s.payload[3] == 'a'
                    && s.payload[4] == 'i' && s.payload[5] == 'n'
                    && s.payload[6] == 'M' && s.payload[7] == 'a'
                    && s.payload[8] == 'p') {
                return new int[]{s.start, s.end};
            }
        }
        return findMpfGainmap(data, p);
    }

    /**
     * Parse the MPF APP2 segment to locate the secondary image (gainmap).
     * Returns [start, end] byte range of the gainmap JPEG, or null.
     */
    private int[] findMpfGainmap(byte[] data, Jpeg.Parsed p) {
        try {
            // Find MPF APP2 segment
            Jpeg.Seg mpfSeg = null;
            for (Jpeg.Seg s : p.segs) {
                if (Jpeg.isMpf(s)) {
                    mpfSeg = s;
                    break;
                }
            }
            if (mpfSeg == null) {
                android.util.Log.i("HdrBridge", "MPF: no APP2 MPF segment found");
                return null;
            }

            byte[] mpf = mpfSeg.payload;
            android.util.Log.i("HdrBridge", "MPF: payload=" + mpf.length + " bytes, head=" + bytesToHex(mpf, Math.min(48, mpf.length)));
            // MPF payload structure:
            // 0-3:   'MPF\0'
            // 4-5:   version (0x0100)
            // 6-9:   offset to MP Entry table (big-endian) = 10
            // 10-25: Entry 0 (main image, 16 bytes)
            // 26-41: Entry 1 (gainmap, 16 bytes)
            // No entry count field — entries follow directly.
            if (mpf.length < 42) {
                android.util.Log.i("HdrBridge", "MPF: payload too short " + mpf.length);
                return null;
            }
            int entryTableOffset = ((mpf[6] & 0xFF) << 24) | ((mpf[7] & 0xFF) << 16)
                    | ((mpf[8] & 0xFF) << 8) | (mpf[9] & 0xFF);
            android.util.Log.i("HdrBridge", "MPF: entryTableOffset=" + entryTableOffset);
            if (entryTableOffset != 10) {
                android.util.Log.i("HdrBridge", "MPF: unexpected entryTableOffset, expected 10");
                return null;
            }

            // Entry 1 starts at offset 10 + 16 = 26 (after entry 0)
            int entry1Offset = entryTableOffset + 16;  // skip entry 0 (main image)
            // Each MP Entry: 16 bytes
            // 0-3: Image ID, 4-7: Image type, 8-11: Image size, 12-15: Image data offset
            if (entry1Offset + 16 > mpf.length) return null;
            int imgSize = ((mpf[entry1Offset + 8] & 0xFF) << 24) | ((mpf[entry1Offset + 9] & 0xFF) << 16)
                    | ((mpf[entry1Offset + 10] & 0xFF) << 8) | (mpf[entry1Offset + 11] & 0xFF);
            int imgOffset = ((mpf[entry1Offset + 12] & 0xFF) << 24) | ((mpf[entry1Offset + 13] & 0xFF) << 16)
                    | ((mpf[entry1Offset + 14] & 0xFF) << 8) | (mpf[entry1Offset + 15] & 0xFF);
            android.util.Log.i("HdrBridge", "MPF: entry1 size=" + imgSize + " offset=" + imgOffset + " dataLen=" + data.length);

            // imgOffset is from the START of the JPEG file (absolute)
            int start = imgOffset;
            int end = imgOffset + imgSize;
            if (start < 0 || end > data.length || start >= end) {
                android.util.Log.i("HdrBridge", "MPF: invalid range [" + start + "," + end + "] dataLen=" + data.length);
                return null;
            }

            // Verify it's a JPEG (SOI marker)
            if ((data[start] & 0xFF) != 0xFF || (data[start + 1] & 0xFF) != 0xD8) {
                android.util.Log.i("HdrBridge", "MPF: not a JPEG at offset " + start + ": " + Integer.toHexString(data[start] & 0xFF) + Integer.toHexString(data[start + 1] & 0xFF));
                return null;
            }

            return new int[]{start, end};
        } catch (Throwable t) {
            android.util.Log.i("HdrBridge", "MPF: exception " + t);
            return null;
        }
    }

    private static String bytesToHex(byte[] bytes, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len && i < bytes.length; i++) {
            sb.append(String.format("%02X", bytes[i]));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ selection
    private void pickImage() {
        Intent i = new Intent(Intent.ACTION_PICK,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
        i.setType("image/*");
        startActivityForResult(i, PICK);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK || resultCode != RESULT_OK || data == null
                || data.getData() == null) {
            return;
        }
        pendingMode = -1;
        loadUri(data.getData());
    }

    private byte[] readUri(Uri uri) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) {
                throw new IllegalStateException("stream null");
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    private String queryName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String s = c.getString(0);
                if (s != null && s.length() > 0) {
                    return s;
                }
            }
        } catch (RuntimeException ignored) {
        }
        // file:// and untitled content:// URIs carry the name in the path
        String last = uri.getLastPathSegment();
        if (last != null) {
            int slash = last.lastIndexOf('/');
            if (slash >= 0) {
                last = last.substring(slash + 1);
            }
            if (last.length() > 0) {
                return last;
            }
        }
        return "image.jpg";
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
