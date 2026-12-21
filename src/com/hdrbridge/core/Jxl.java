package com.hdrbridge.core;

/**
 * JPEG XL identification.
 *
 * <p>Recognition only: Android exposes no JXL decoder to apps. The
 * system image does ship {@code /system/lib64/libjxl.so}, but nothing
 * links it from the graphics stack (only the DNG SDK does) and it is
 * absent from {@code public.libraries.txt}, so {@code ImageDecoder}
 * reports {@code image/jxl} as unsupported and {@code BitmapFactory}
 * fails on the file. Until that changes, all this class can do is tell
 * the user what they opened.
 */
public final class Jxl {
    /** Container signature: {@code 00 00 00 0C 'JXL ' 0D 0A 87 0A}. */
    private static final int[] SIG = {0, 0, 0, 0x0C, 'J', 'X', 'L', ' ', 0x0D, 0x0A, 0x87, 0x0A};

    private Jxl() {}

    public static boolean isJxl(byte[] b) {
        if (b == null) return false;
        // a naked codestream starts with the signature FF 0A
        if (b.length >= 2 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0x0A) return true;
        if (b.length < SIG.length) return false;
        for (int i = 0; i < SIG.length; i++) {
            if ((b[i] & 0xFF) != SIG[i]) return false;
        }
        return true;
    }

    /**
     * True when the container carries a {@code jhgm} box, i.e. an HDR
     * gain map stored the JXL way (JXL-native metadata plus a second
     * full-size codestream), not as an ISO 21496-1 {@code tmap}.
     */
    public static boolean hasGainMap(byte[] b) {
        if (!isJxl(b) || b.length < 20) return false;
        int off = 12;                      // past the file signature
        while (off + 8 <= b.length) {
            long size = boxSize(b, off);
            if (size < 8) return false;
            String type = typeAt(b, off);
            if ("jhgm".equals(type)) return true;
            if (size > b.length - off) return false;
            off += (int) size;
        }
        return false;
    }

    /** Message shown when a JXL file is picked. */
    public static String unsupported(byte[] b) {
        String why = "：Android 未向应用提供 JXL 解码器";
        return hasGainMap(b)
                ? "JPEG XL 暂不支持（本文件含 jhgm 增益图）" + why
                : "JPEG XL 暂不支持" + why;
    }

    private static long boxSize(byte[] b, int off) {
        long v = ((long) (b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
        if (v == 1) {
            if (off + 16 > b.length) return -1;
            v = 0;
            for (int i = 0; i < 8; i++) v = (v << 8) | (b[off + 8 + i] & 0xFF);
            return v;                      // sizes that large never fit in an array
        }
        return v == 0 ? b.length - off : v;
    }

    private static String typeAt(byte[] b, int off) {
        return new String(new char[]{
                (char) (b[off + 4] & 0xFF), (char) (b[off + 5] & 0xFF),
                (char) (b[off + 6] & 0xFF), (char) (b[off + 7] & 0xFF)});
    }
}
