package com.tongluosao.gallerysync.core;

import java.nio.charset.StandardCharsets;

/** Pure-Java WebP/GIF dimension probes. */
final class WebpGifDims {
    private WebpGifDims() {}

    /** Returns {width,height} or null when unreadable. */
    static int[] read(byte[] d) {
        if (d == null || d.length < 16) return null;
        if (d[0] == 'R' && d[1] == 'I' && d[2] == 'F' && d[3] == 'F' && d[8] == 'W' && d[9] == 'E'
                && d[10] == 'B' && d[11] == 'P') {
            String chunk = new String(d, 12, 4, StandardCharsets.US_ASCII);
            if ("VP8X".equals(chunk) && d.length >= 30) {
                int w = 1 + ((d[24] & 0xff) | ((d[25] & 0xff) << 8) | ((d[26] & 0xff) << 16));
                int h = 1 + ((d[27] & 0xff) | ((d[28] & 0xff) << 8) | ((d[29] & 0xff) << 16));
                return sane(w, h);
            }
            if ("VP8 ".equals(chunk) && d.length >= 30 && (d[23] & 0xff) == 0x9d && (d[24] & 0xff) == 0x01
                    && (d[25] & 0xff) == 0x2a) {
                int w = ((d[26] & 0xff) | ((d[27] & 0xff) << 8)) & 0x3fff;
                int h = ((d[28] & 0xff) | ((d[29] & 0xff) << 8)) & 0x3fff;
                return sane(w, h);
            }
            if ("VP8L".equals(chunk) && d.length >= 25 && (d[20] & 0xff) == 0x2f) {
                int b0 = d[21] & 0xff, b1 = d[22] & 0xff, b2 = d[23] & 0xff, b3 = d[24] & 0xff;
                int w = 1 + (((b1 & 0x3f) << 8) | b0);
                int h = 1 + (((b3 & 0x0f) << 10) | (b2 << 2) | ((b1 & 0xc0) >> 6));
                return sane(w, h);
            }
            return null;
        }
        if (d[0] == 'G' && d[1] == 'I' && d[2] == 'F' && d[3] == '8') {
            int w = (d[6] & 0xff) | ((d[7] & 0xff) << 8);
            int h = (d[8] & 0xff) | ((d[9] & 0xff) << 8);
            return sane(w, h);
        }
        return null;
    }

    private static int[] sane(int w, int h) {
        return w > 0 && h > 0 && w <= 1_000_000 && h <= 1_000_000 ? new int[]{w, h} : null;
    }
}
