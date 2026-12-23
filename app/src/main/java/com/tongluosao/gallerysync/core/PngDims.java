package com.tongluosao.gallerysync.core;

/** Pure-Java PNG/WebP/GIF dimension probes (IHDR / VP8x / logical screen). */
final class PngDims {
    private PngDims() {}

    /** Returns {width,height} or null when not a PNG / unreadable. */
    static int[] read(byte[] data) {
        if (data == null || data.length < 24) return null;
        if ((data[0] & 0xff) != 0x89 || data[1] != 'P' || data[2] != 'N' || data[3] != 'G') return null;
        int w = ((data[16] & 0xff) << 24) | ((data[17] & 0xff) << 16) | ((data[18] & 0xff) << 8) | (data[19] & 0xff);
        int h = ((data[20] & 0xff) << 24) | ((data[21] & 0xff) << 16) | ((data[22] & 0xff) << 8) | (data[23] & 0xff);
        if (w <= 0 || h <= 0 || w > 1_000_000 || h > 1_000_000) return null;
        return new int[]{w, h};
    }
}
