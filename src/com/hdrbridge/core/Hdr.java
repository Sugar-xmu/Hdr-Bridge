package com.hdrbridge.core;

/**
 * Transfer functions and the app's absolute-luminance model.
 *
 * <p>Ultra HDR JPEGs carry an SDR base, so their "uHDR" is composed by
 * multiplying the base with a gain map and the axis is the relative
 * brightness of an sRGB code. A PQ (or HLG) AVIF carries an HDR base
 * instead: the code value <em>is</em> the light, device independent,
 * and the only composition left is the display's own tone mapping.
 * Everything that used to assume "code == sRGB" has to ask this class
 * instead.
 */
public final class Hdr {

    public static final int SDR = 0;
    public static final int PQ = 1;
    public static final int HLG = 2;

    /** BT.2408 reference white: "0 EV" on the histogram axis. */
    public static final float WHITE_NIT = 203f;

    /**
     * BT.2100 HLG nominal system luminance: code 1.0 means this much
     * light, whatever the panel can actually do.
     */
    public static final float HLG_NOMINAL_NIT = 1000f;

    /** ST 2084 peak. */
    private static final float PQ_PEAK = 10000f;

    private Hdr() {
    }

    /** Map an nclx transfer characteristic to this class' constant. */
    public static int ofTransfer(int nclxTransfer) {
        switch (nclxTransfer) {
            case Avif.TRC_PQ:
                return PQ;
            case Avif.TRC_HLG:
                return HLG;
            default:
                return SDR;
        }
    }

    public static String name(int transfer) {
        switch (transfer) {
            case PQ:
                return "PQ";
            case HLG:
                return "HLG";
            default:
                return "SDR";
        }
    }

    /** sRGB code (0..1) to linear light, relative to SDR white. */
    public static float srgbToLinear(float s) {
        if (!(s > 0f)) {
            return 0f;
        }
        if (s <= 0.04045f) {
            return s / 12.92f;
        }
        return (float) Math.pow((s + 0.055f) / 1.055f, 2.4f);
    }

    /** ST 2084 EOTF: normalised code (0..1) to absolute luminance in cd/m². */
    public static float pqNits(float code) {
        if (!(code > 0f)) {
            return 0f;
        }
        float c = Math.min(1f, code);
        float m1 = 2610f / 16384f;
        float m2 = 2523f / 4096f * 128f;
        float c1 = 3424f / 4096f;
        float c2 = 2413f / 4096f * 32f;
        float c3 = 2392f / 4096f * 32f;
        double p = Math.pow(c, 1.0 / m2);
        double num = Math.max(p - c1, 0.0);
        double den = c2 - c3 * p;
        if (den <= 0.0) {
            return 0f;
        }
        return (float) (PQ_PEAK * Math.pow(num / den, 1.0 / m1));
    }

    /**
     * BT.2100 HLG: inverse OETF followed by the OOTF for a system whose
     * nominal peak is {@code peakNit}. The signal is relative, so the
     * absolute result only means something together with that peak
     * ({@link #HLG_NOMINAL_NIT} unless a production says otherwise).
     */
    public static float hlgNits(float code, float peakNit) {
        if (!(code > 0f)) {
            return 0f;
        }
        float e = Math.min(1f, code);
        float a = 0.17883277f;
        float b = 1f - 4f * a;
        float c = 0.5f - a * (float) Math.log(4f * a);
        float u = e <= 0.5f
                ? e * e / 3f
                : (float) ((Math.exp((e - c) / a) + b) / 12.0);
        // 1.2 system gamma is the BT.2100 OOTF for a 1000 nit system
        float gamma = 1.2f;
        float y = (float) Math.pow(u, gamma);
        return Math.max(0f, peakNit) * y;
    }

    /**
     * Absolute luminance of a normalised code under the given transfer.
     *
     * <p>HLG carries no peak in the file: the OOTF has to be anchored to
     * the nominal system luminance of the production, which is 1000 nit
     * in BT.2100 and is what users of this app get. Anchoring it to the
     * panel instead would make the same file read as 450 nit on one
     * phone and 1600 on the next, and would mean an HLG base could never
     * exceed the display — the panel is allowed to (and does) tone map.
     */
    public static float nits(float code, int transfer) {
        return nits(code, transfer, HLG_NOMINAL_NIT);
    }

    /** Absolute luminance of a normalised code under the given transfer. */
    public static float nits(float code, int transfer, float peakNit) {
        switch (transfer) {
            case PQ:
                return pqNits(code);
            case HLG:
                return hlgNits(code, peakNit);
            default:
                return srgbToLinear(code) * WHITE_NIT;
        }
    }

    /** Brightness relative to the 203 nit reference white, as the axis wants. */
    public static float value(float code, int transfer, float peakNit) {
        return nits(code, transfer, peakNit) / WHITE_NIT;
    }

    /**
     * 256-entry code → axis value table. Identical in shape to the old
     * sRGB-only table, just transfer aware.
     */
    public static float[] lut(int transfer, float peakNit) {
        float[] out = new float[256];
        for (int i = 0; i < 256; i++) {
            out[i] = value(i / 255f, transfer, peakNit);
        }
        return out;
    }
}
