package com.hdrbridge.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal ISO-BMFF reader for AVIF / HEIF still images.
 *
 * <p>Only what the viewer needs: the primary item's geometry and colour
 * description (ispe / pixi / av1C / colr), the item inventory, and the
 * auxiliary-item wiring that tells an HDR gain map apart from an alpha
 * plane (iref {@code auxl} + auxC urn + ISO 21496-1 {@code tmap}).
 *
 * <p>This class is deliberately free of Android types so it can be unit
 * tested off-device.
 */
public final class Avif {

    /** nclx transfer characteristics (ISO/IEC 23091-2). */
    public static final int TRC_BT709 = 1;
    public static final int TRC_SRGB = 13;
    public static final int TRC_PQ = 16;
    public static final int TRC_HLG = 18;

    public static final class Info {
        public boolean avif;
        public String majorBrand = "";
        public final List<String> brands = new ArrayList<>();
        public int primaryId;
        public final Map<Integer, String> itemTypes = new LinkedHashMap<>();
        public final Map<Integer, String> itemNames = new LinkedHashMap<>();

        public int width;
        public int height;
        public int depth;                       // primary item bit depth
        public int channels;
        public int primaries = -1;
        public int transfer = -1;
        public int matrix = -1;
        public boolean fullRange;
        public boolean hasIcc;

        public boolean hasGainMap;
        public int gainMapItem;
        public String gainMapUrn = "";
        public boolean hasAlphaAux;
        public boolean hasIso81496;

        public boolean isHdr() {
            return transfer == TRC_PQ || transfer == TRC_HLG;
        }

        public String transferName() {
            switch (transfer) {
                case TRC_PQ:
                    return "PQ";
                case TRC_HLG:
                    return "HLG";
                case TRC_SRGB:
                case TRC_BT709:
                    return "SDR";
                case -1:
                    return "?";
                default:
                    return "T" + transfer;
            }
        }

        public String primariesName() {
            switch (primaries) {
                case 1:
                    return "BT.709";
                case 9:
                    return "BT.2020";
                case 12:
                    return "P3";
                case -1:
                    return "?";
                default:
                    return "P" + primaries;
            }
        }

        /** Compact one-line summary for the info strip and the log. */
        public String describe() {
            StringBuilder sb = new StringBuilder();
            sb.append("AVIF ").append(width).append('×').append(height);
            if (depth > 0) {
                sb.append(' ').append(depth).append("bit");
            }
            if (transfer >= 0) {
                sb.append(' ').append(transferName());
            }
            if (primaries >= 0) {
                sb.append('/').append(primariesName());
            }
            if (hasIcc) {
                sb.append(" ICC");
            }
            if (hasGainMap) {
                sb.append(" +gainmap");
            }
            return sb.toString();
        }
    }

    private Avif() {
    }

    public static boolean isAvif(byte[] b) {
        return b != null && b.length >= 12 && "ftyp".equals(type(b, 4));
    }

    /** Parse the container; never throws, returns {@code null} on garbage. */
    public static Info parse(byte[] b) {
        if (b == null || b.length < 16) {
            return null;
        }
        try {
            return doParse(b);
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------- internals

    private static final class Box {
        final String type;
        final int body;
        final int end;

        Box(String type, int body, int end) {
            this.type = type;
            this.body = body;
            this.end = end;
        }
    }

    private static final class Prop {
        String type;
        int w;
        int h;
        int[] depths;
        int primaries = -1;
        int transfer = -1;
        int matrix = -1;
        boolean fullRange;
        boolean icc;
        String urn = "";
        int bitDepth;
    }

    private static final class Ref {
        String type;
        int from;
        int[] to;
    }

    private static Info doParse(byte[] b) {
        Info info = new Info();
        List<Box> top = children(b, 0, b.length);
        for (Box box : top) {
            if ("ftyp".equals(box.type)) {
                info.avif = true;
                info.majorBrand = type(b, box.body);
                int p = box.body + 8;
                while (p + 4 <= box.end) {
                    info.brands.add(type(b, p));
                    p += 4;
                }
            }
        }
        if (!info.avif) {
            return null;
        }

        List<Prop> props = new ArrayList<>();
        Map<Integer, List<Integer>> assoc = new LinkedHashMap<>();
        List<Ref> refs = new ArrayList<>();
        boolean tmap = false;

        for (Box box : top) {
            if (!"meta".equals(box.type)) {
                continue;
            }
            for (Box m : children(b, box.body + 4, box.end)) {
                switch (m.type) {
                    case "pitm": {
                        int ver = u8(b, m.body);
                        info.primaryId = ver == 0 ? u16(b, m.body + 4) : (int) u32(b, m.body + 4);
                        break;
                    }
                    case "iinf":
                        parseIinf(b, m, info);
                        break;
                    case "iprp":
                        for (Box c : children(b, m.body, m.end)) {
                            if ("ipco".equals(c.type)) {
                                for (Box p : children(b, c.body, c.end)) {
                                    props.add(parseProp(b, p));
                                }
                            } else if ("ipma".equals(c.type)) {
                                parseIpma(b, c, assoc);
                            }
                        }
                        break;
                    case "iref":
                        parseIref(b, m, refs);
                        break;
                    case "tmap":
                        tmap = true;
                        break;
                    default:
                        break;
                }
            }
        }
        info.hasIso81496 = tmap;

        // primary item's properties
        List<Integer> mine = assoc.get(info.primaryId);
        if (mine != null) {
            for (int idx : mine) {
                if (idx < 1 || idx > props.size()) {
                    continue;
                }
                Prop p = props.get(idx - 1);
                if (p == null) {
                    continue;
                }
                switch (p.type) {
                    case "ispe":
                        info.width = p.w;
                        info.height = p.h;
                        break;
                    case "pixi":
                        if (p.depths != null && p.depths.length > 0) {
                            info.depth = p.depths[0];
                            info.channels = p.depths.length;
                        }
                        break;
                    case "av1C":
                        if (info.depth == 0) {
                            info.depth = p.bitDepth > 0 ? p.bitDepth : 8;
                        }
                        break;
                    case "colr":
                        info.primaries = p.primaries;
                        info.transfer = p.transfer;
                        info.matrix = p.matrix;
                        info.fullRange = p.fullRange;
                        info.hasIcc |= p.icc;
                        break;
                    case "tmap":
                        info.hasIso81496 = true;
                        break;
                    default:
                        break;
                }
            }
        }

        // auxiliary items: alpha vs HDR gain map
        for (Ref r : refs) {
            if (!"auxl".equals(r.type)) {
                continue;
            }
            for (int aux : r.to) {
                String urn = "";
                List<Integer> list = assoc.get(aux);
                if (list != null) {
                    for (int idx : list) {
                        if (idx >= 1 && idx <= props.size()) {
                            Prop p = props.get(idx - 1);
                            if (p != null && "auxC".equals(p.type)) {
                                urn = p.urn;
                            }
                        }
                    }
                }
                if (urn.contains("alpha")) {
                    info.hasAlphaAux = true;
                } else {
                    info.hasGainMap = true;
                    info.gainMapItem = aux;
                    info.gainMapUrn = urn;
                }
            }
        }
        return info;
    }

    private static void parseIinf(byte[] b, Box m, Info info) {
        int ver = u8(b, m.body);
        int p = m.body + 4;
        long count;
        if (ver == 0) {
            count = u16(b, p);
            p += 2;
        } else {
            count = u32(b, p);
            p += 4;
        }
        for (int i = 0; i < count && p + 8 <= m.end; i++) {
            long size = u32(b, p);
            String t = type(b, p + 4);
            int body = p + 8;
            int end = (int) Math.min(m.end, p + size);
            if (!"infe".equals(t)) {
                p = end;
                continue;
            }
            int v = u8(b, body);
            int q = body + 4;
            if (v >= 2) {
                int id = u16(b, q);
                q += 4;                       // item_id + protection_index
                String itemType = type(b, q);
                q += 4;
                info.itemTypes.put(id, itemType);
                info.itemNames.put(id, cstring(b, q, end));
            } else {
                int id = u16(b, q);
                q += 4;
                info.itemNames.put(id, cstring(b, q, end));
            }
            p = end;
        }
    }

    private static void parseIpma(byte[] b, Box m, Map<Integer, List<Integer>> out) {
        int ver = u8(b, m.body);
        int flags = (int) (u32(b, m.body) & 0xFFFFFF);
        int p = m.body + 4;
        long entries = u32(b, p);
        p += 4;
        for (int i = 0; i < entries && p < m.end; i++) {
            int id = ver < 1 ? u16(b, p) : (int) u32(b, p);
            p += ver < 1 ? 2 : 4;
            int n = u8(b, p++);
            List<Integer> list = new ArrayList<>();
            for (int k = 0; k < n; k++) {
                int v;
                if ((flags & 1) != 0) {
                    v = u16(b, p);
                    p += 2;
                } else {
                    v = u8(b, p++);
                }
                list.add(v & 0x7FFF);
            }
            out.put(id, list);
        }
    }

    private static void parseIref(byte[] b, Box m, List<Ref> out) {
        int ver = u8(b, m.body);
        int width = ver == 0 ? 2 : 4;
        for (Box r : children(b, m.body + 4, m.end)) {
            int p = r.body;
            if (p + width + 2 > r.end) {
                continue;
            }
            Ref ref = new Ref();
            ref.type = r.type;
            ref.from = width == 2 ? u16(b, p) : (int) u32(b, p);
            p += width;
            int n = u16(b, p);
            p += 2;
            ref.to = new int[n];
            for (int i = 0; i < n && p + width <= r.end; i++) {
                ref.to[i] = width == 2 ? u16(b, p) : (int) u32(b, p);
                p += width;
            }
            out.add(ref);
        }
    }

    private static Prop parseProp(byte[] b, Box p) {
        Prop out = new Prop();
        out.type = p.type;
        switch (p.type) {
            case "ispe":
                out.w = (int) u32(b, p.body + 4);
                out.h = (int) u32(b, p.body + 8);
                break;
            case "pixi": {
                int n = u8(b, p.body + 4);
                int[] d = new int[Math.min(n, 4)];
                for (int i = 0; i < d.length && p.body + 5 + i < p.end; i++) {
                    d[i] = u8(b, p.body + 5 + i);
                }
                out.depths = d;
                break;
            }
            case "colr": {
                String kind = type(b, p.body);
                if ("nclx".equals(kind) && p.body + 11 <= p.end) {
                    out.primaries = u16(b, p.body + 4);
                    out.transfer = u16(b, p.body + 6);
                    out.matrix = u16(b, p.body + 8);
                    out.fullRange = (u8(b, p.body + 10) & 0x80) != 0;
                } else if ("prof".equals(kind) || "rICC".equals(kind)) {
                    out.icc = true;
                }
                break;
            }
            case "av1C": {
                // marker(1) version(7) | profile(3) level(5) |
                // tier high_bitdepth twelve_bit mono subx suby chromapos
                int cfg = u8(b, p.body + 2);
                out.bitDepth = (cfg & 0x20) != 0 ? ((cfg & 0x10) != 0 ? 12 : 10) : 8;
                break;
            }
            case "auxC":
                out.urn = cstring(b, p.body + 4, p.end);
                break;
            default:
                break;
        }
        return out;
    }

    // ------------------------------------------------------------ byte access

    private static List<Box> children(byte[] b, int from, int to) {
        List<Box> out = new ArrayList<>();
        int i = from;
        while (i + 8 <= to) {
            long size = u32(b, i);
            String t = type(b, i + 4);
            int hdr = 8;
            if (size == 1) {
                if (i + 16 > to) {
                    break;
                }
                size = u64(b, i + 8);
                hdr = 16;
            } else if (size == 0) {
                size = to - i;
            }
            if (size < hdr || i + size > to) {
                break;
            }
            out.add(new Box(t, i + hdr, (int) (i + size)));
            i += (int) size;
        }
        return out;
    }

    private static int u8(byte[] b, int o) {
        return b[o] & 0xFF;
    }

    private static int u16(byte[] b, int o) {
        return ((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF);
    }

    private static long u32(byte[] b, int o) {
        return ((long) (b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16)
                | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }

    private static long u64(byte[] b, int o) {
        return (u32(b, o) << 32) | u32(b, o + 4);
    }

    private static String type(byte[] b, int o) {
        if (o < 0 || o + 4 > b.length) {
            return "";
        }
        return new String(b, o, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    private static String cstring(byte[] b, int o, int end) {
        int n = 0;
        while (o + n < end && b[o + n] != 0) {
            n++;
        }
        return new String(b, o, n, java.nio.charset.StandardCharsets.ISO_8859_1);
    }
}
