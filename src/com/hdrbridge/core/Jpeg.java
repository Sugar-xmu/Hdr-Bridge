package com.hdrbridge.core;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/** JPEG marker-segment parsing and serialisation. */
public final class Jpeg {

    public static final class Seg {
        public final int start, end, marker;
        public final byte[] payload;

        Seg(int start, int end, int marker, byte[] payload) {
            this.start = start;
            this.end = end;
            this.marker = marker;
            this.payload = payload;
        }
    }

    public static final class Parsed {
        public final List<Seg> segs;
        public final int scan;   // offset of entropy data right after SOS header

        Parsed(List<Seg> segs, int scan) {
            this.segs = segs;
            this.scan = scan;
        }
    }

    private Jpeg() {
    }

    public static int u16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    public static long u32(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    public static byte[] slice(byte[] b, int from, int to) {
        byte[] out = new byte[to - from];
        System.arraycopy(b, from, out, 0, to - from);
        return out;
    }

    /** Parse header segments; returns segments plus the scan-data offset. */
    public static Parsed parse(byte[] buf) {
        List<Seg> out = new ArrayList<>();
        int i = (buf.length >= 2 && (buf[0] & 0xFF) == 0xFF && (buf[1] & 0xFF) == 0xD8) ? 2 : 0;
        while (i < buf.length - 1) {
            if ((buf[i] & 0xFF) != 0xFF) {
                break;
            }
            int start = i;
            while (i < buf.length && (buf[i] & 0xFF) == 0xFF) {
                i++;
            }
            if (i >= buf.length) {
                break;
            }
            int marker = buf[i++] & 0xFF;
            if (marker == 0xDA) {
                int ln = u16(buf, i);
                out.add(new Seg(start, i + ln, marker, slice(buf, i + 2, i + ln)));
                return new Parsed(out, i + ln);
            }
            if (marker == 0xD9) {
                return new Parsed(out, i);
            }
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD8)) {
                continue;
            }
            int ln = u16(buf, i);
            out.add(new Seg(start, i + ln, marker, slice(buf, i + 2, i + ln)));
            i += ln;
        }
        return new Parsed(out, i);
    }

    /** Serialise one APPn-style segment: FF marker length payload. */
    public static byte[] segBytes(int marker, byte[] payload) {
        if (payload.length + 2 > 0xFFFF) {
            throw new IllegalArgumentException("segment too large: " + payload.length);
        }
        byte[] out = new byte[payload.length + 4];
        out[0] = (byte) 0xFF;
        out[1] = (byte) marker;
        out[2] = (byte) ((payload.length + 2) >> 8);
        out[3] = (byte) (payload.length + 2);
        System.arraycopy(payload, 0, out, 4, payload.length);
        return out;
    }

    public static boolean isMpf(Seg s) {
        return s.marker == 0xE2 && s.payload.length >= 4
                && s.payload[0] == 'M' && s.payload[1] == 'P'
                && s.payload[2] == 'F' && s.payload[3] == 0;
    }

    public static boolean isIso21496(Seg s) {
        if (s.marker != 0xE2) {
            return false;
        }
        byte[] urn = "urn:iso:std:iso:ts:21496:-1\0".getBytes();
        int n = Math.min(urn.length, Math.min(s.payload.length, 64));
        for (int i = 0; i < n; i++) {
            if (s.payload[i] != urn[i]) {
                return false;
            }
        }
        return s.payload.length >= urn.length;
    }

    public static boolean isHdrgmXmp(Seg s) {
        if (s.marker != 0xE1 || s.payload.length < 200) {
            return false;
        }
        String head = new String(s.payload, 0, Math.min(200, s.payload.length),
                java.nio.charset.StandardCharsets.ISO_8859_1);
        return head.contains("<x:xmpmeta") && contains(s.payload, "hdrgm".getBytes());
    }

    public static boolean isExif(Seg s) {
        return s.marker == 0xE1 && s.payload.length >= 6
                && s.payload[0] == 'E' && s.payload[1] == 'x' && s.payload[2] == 'i'
                && s.payload[3] == 'f' && s.payload[4] == 0 && s.payload[5] == 0;
    }

    static boolean contains(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    /** Insert extra segments immediately before start-of-scan. */
    public static byte[] insertBeforeSos(byte[] jpeg, byte[]... extras) {
        Parsed p = parse(jpeg);
        int cut = -1;
        for (Seg s : p.segs) {
            if (s.marker == 0xDA) {
                cut = s.start;
                break;
            }
        }
        if (cut < 0) {
            throw new IllegalArgumentException("no start-of-scan marker");
        }
        ByteArrayOutputStream bo = new ByteArrayOutputStream(jpeg.length + 4096);
        bo.write(jpeg, 0, cut);
        for (byte[] extra : extras) {
            bo.write(extra, 0, extra.length);
        }
        bo.write(jpeg, cut, jpeg.length - cut);
        return bo.toByteArray();
    }

    public static Seg findByMarker(List<Seg> segs, int marker) {
        for (Seg s : segs) {
            if (s.marker == marker) {
                return s;
            }
        }
        return null;
    }

    public static Seg findExif(List<Seg> segs) {
        for (Seg s : segs) {
            if (isExif(s)) {
                return s;
            }
        }
        return null;
    }

    public static Seg findMpf(List<Seg> segs) {
        for (Seg s : segs) {
            if (isMpf(s)) {
                return s;
            }
        }
        return null;
    }

    public static Seg findIso(List<Seg> segs) {
        for (Seg s : segs) {
            if (isIso21496(s)) {
                return s;
            }
        }
        return null;
    }
}
