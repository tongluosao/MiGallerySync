package com.tongluosao.gallerysync.core;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal HEIF/HEIC EXIF reader (iinf/iloc) ported from the C++ heif_exif.cpp contract
 * (spec §3.1): read-only, bounded (max meta 8 MiB, EXIF 4 MiB, boxes 512, items 4096,
 * extents 64). Returns the whitelisted EXIF tags; malformed input yields null.
 */
final class HeifExif {

    private static final int MAX_META_BYTES = 8 * 1024 * 1024;
    private static final int MAX_EXIF_BYTES = 4 * 1024 * 1024;
    private static final int MAX_BOXES = 512;
    private static final int MAX_ITEMS = 4096;
    private static final int MAX_EXTENTS = 64;

    private HeifExif() {
    }

    private static final class Box {
        String type;
        long payloadOffset;
        long payloadLength;
    }

    private static final class Extent {
        long offset;
        long length;
    }

    private static final class ItemLoc {
        int method;
        long baseOffset;
        final List<Extent> extents = new ArrayList<>();
    }

    static MetaV2.Exif read(byte[] head) {
        if (head == null || head.length < 16) return null;
        try {
            // Top-level boxes: locate meta.
            int pos = 0;
            int boxes = 0;
            Box meta = null;
            while (pos + 8 <= head.length && boxes++ < MAX_BOXES) {
                long size = u32(head, pos);
                String type = fourcc(head, pos + 4);
                int header = 8;
                if (size == 1L) {
                    if (pos + 16 > head.length) break;
                    size = u64(head, pos + 8);
                    header = 16;
                } else if (size == 0L) {
                    size = head.length - pos;
                }
                if (size < header || pos + size > head.length) break;
                if ("meta".equals(type)) {
                    meta = new Box();
                    meta.type = type;
                    meta.payloadOffset = pos + header;
                    meta.payloadLength = size - header;
                    break;
                }
                pos += (int) size;
            }
            if (meta == null || meta.payloadLength > MAX_META_BYTES) return null;
            int metaStart = (int) meta.payloadOffset;
            int metaEnd = (int) (meta.payloadOffset + meta.payloadLength);
            // meta is a FullBox: version/flags then child boxes.
            if (metaStart + 4 > metaEnd) return null;
            Box iinf = null;
            Box iloc = null;
            Box idat = null;
            int p = metaStart + 4;
            int n = 0;
            while (p + 8 <= metaEnd && n++ < MAX_BOXES) {
                long size = u32(head, p);
                String type = fourcc(head, p + 4);
                int header = 8;
                if (size == 1L) {
                    if (p + 16 > metaEnd) break;
                    size = u64(head, p + 8);
                    header = 16;
                } else if (size == 0L) {
                    size = metaEnd - p;
                }
                if (size < header || p + size > metaEnd) break;
                Box b = new Box();
                b.type = type;
                b.payloadOffset = p + header;
                b.payloadLength = size - header;
                if ("iinf".equals(type)) iinf = b;
                else if ("iloc".equals(type)) iloc = b;
                else if ("idat".equals(type)) idat = b;
                p += (int) size;
            }
            if (iinf == null || iloc == null) return null;
            int exifId = parseIinf(head, iinf);
            if (exifId < 0) return null;
            ItemLoc loc = parseIloc(head, iloc, exifId);
            if (loc == null) return null;
            byte[] exif = readItem(head, loc, idat);
            if (exif == null || exif.length < 8) return null;
            int tiffAt = 0;
            if (exif.length >= 6 && exif[0] == 'E' && exif[1] == 'x' && exif[2] == 'i' && exif[3] == 'f') {
                tiffAt = 6;
            }
            if (exif.length - tiffAt < 8) return null;
            byte[] tiff = new byte[exif.length - tiffAt];
            System.arraycopy(exif, tiffAt, tiff, 0, tiff.length);
            return JpegExif.readTiffTags(tiff);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int parseIinf(byte[] d, Box b) {
        int start = (int) b.payloadOffset;
        int end = (int) (b.payloadOffset + b.payloadLength);
        if (start + 6 > end) return -1;
        int version = d[start] & 0xff;
        int p = start + 4;
        long count = version == 0 ? u16(d, p) : u32(d, p);
        p += version == 0 ? 2 : 4;
        if (count > MAX_ITEMS) return -1;
        int n = 0;
        while (p + 8 <= end && n++ < MAX_ITEMS) {
            long size = u32(d, p);
            String type = fourcc(d, p + 4);
            int header = 8;
            if (size < header || p + size > end) break;
            if ("infe".equals(type)) {
                int q = p + header;
                if (q + 4 > end) break;
                int ver = d[q] & 0xff;
                if (ver >= 2) {
                    if (q + 8 > end) break;
                    int id;
                    int t;
                    if (ver == 2) {
                        id = (int) u16(d, q + 4);
                        t = q + 8;
                    } else {
                        id = (int) u32(d, q + 4);
                        t = q + 10;
                    }
                    if (t + 4 <= end && "Exif".equals(fourcc(d, t))) return id;
                } else {
                    int nameStart = q + 4;
                    int nameEnd = nameStart;
                    while (nameEnd < end && d[nameEnd] != 0) nameEnd++;
                    String name = new String(d, nameStart, nameEnd - nameStart, StandardCharsets.UTF_8);
                    if ("Exif".equals(name) && q + 4 <= end) return (int) u16(d, q + 4);
                }
            }
            p += (int) size;
        }
        return -1;
    }

    private static ItemLoc parseIloc(byte[] d, Box b, int wantedId) {
        int start = (int) b.payloadOffset;
        int end = (int) (b.payloadOffset + b.payloadLength);
        if (start + 8 > end) return null;
        int version = d[start] & 0xff;
        int b1 = d[start + 4] & 0xff;
        int b2 = d[start + 5] & 0xff;
        int offsetSize = (b1 >> 4) & 0x0f;
        int lengthSize = b1 & 0x0f;
        int baseOffsetSize = (b2 >> 4) & 0x0f;
        int indexSize = (version == 1 || version == 2) ? (b2 & 0x0f) : 0;
        int p = start + 6;
        long count = version < 2 ? u16(d, p) : u32(d, p);
        p += version < 2 ? 2 : 4;
        if (count > MAX_ITEMS) return null;
        for (int i = 0; i < count && p < end; i++) {
            int id;
            if (version < 2) {
                id = (int) u16(d, p);
                p += 2;
            } else {
                id = (int) u32(d, p);
                p += 4;
            }
            int method = 0;
            if (version == 1 || version == 2) {
                if (p + 2 > end) return null;
                method = (int) (u16(d, p) & 0x0f);
                p += 2;
            }
            if (p + 2 > end) return null;
            p += 2; // data_reference_index
            if (p + baseOffsetSize > end) return null;
            long base = readN(d, p, baseOffsetSize);
            p += baseOffsetSize;
            if (p + 2 > end) return null;
            int extentCount = (int) u16(d, p);
            p += 2;
            if (extentCount > MAX_EXTENTS) return null;
            ItemLoc loc = new ItemLoc();
            loc.method = method;
            loc.baseOffset = base;
            for (int e = 0; e < extentCount; e++) {
                if (indexSize > 0) p += indexSize;
                if (p + offsetSize + lengthSize > end) return null;
                long off = readN(d, p, offsetSize);
                p += offsetSize;
                long len = readN(d, p, lengthSize);
                p += lengthSize;
                Extent ex = new Extent();
                ex.offset = off;
                ex.length = len;
                loc.extents.add(ex);
            }
            if (id == wantedId) return loc;
        }
        return null;
    }

    private static byte[] readItem(byte[] d, ItemLoc loc, Box idat) {
        long total = 0;
        for (Extent e : loc.extents) {
            if (e.length < 0 || e.length > MAX_EXIF_BYTES) return null;
            total += e.length;
            if (total > MAX_EXIF_BYTES) return null;
        }
        if (total <= 0) return null;
        byte[] out = new byte[(int) total];
        int at = 0;
        for (Extent e : loc.extents) {
            long base;
            if (loc.method == 1) {
                if (idat == null) return null;
                base = idat.payloadOffset;
            } else if (loc.method == 0) {
                base = 0;
            } else {
                return null;
            }
            long off = base + loc.baseOffset + e.offset;
            if (off < 0 || off + e.length > d.length) return null;
            System.arraycopy(d, (int) off, out, at, (int) e.length);
            at += (int) e.length;
        }
        return out;
    }

    private static long readN(byte[] d, int p, int size) {
        long v = 0;
        for (int i = 0; i < size && p + i < d.length; i++) {
            v = (v << 8) | (d[p + i] & 0xff);
        }
        return v;
    }

    private static int u16(byte[] d, int p) {
        if (p + 2 > d.length) return 0;
        return ((d[p] & 0xff) << 8) | (d[p + 1] & 0xff);
    }

    private static long u32(byte[] d, int p) {
        if (p + 4 > d.length) return 0;
        return ((long) (d[p] & 0xff) << 24) | ((long) (d[p + 1] & 0xff) << 16)
                | ((long) (d[p + 2] & 0xff) << 8) | (d[p + 3] & 0xff);
    }

    private static long u64(byte[] d, int p) {
        if (p + 8 > d.length) return 0;
        long hi = u32(d, p);
        long lo = u32(d, p + 4);
        return (hi << 32) | lo;
    }

    private static String fourcc(byte[] d, int p) {
        if (p + 4 > d.length) return "";
        return new String(d, p, 4, StandardCharsets.US_ASCII);
    }
}
