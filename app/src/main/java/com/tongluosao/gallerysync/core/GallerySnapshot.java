package com.tongluosao.gallerysync.core;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

/**
 * Builds the mgs-meta/2 {@code gallery} snapshot from a cloud row (spec §4.8/§10.5).
 * Pure Java so both upload (ContentResolver cursor) and backfill/self-drive can share it.
 * Only fill-in-when-blank is applied on restore; on upload the snapshot is the row as-is.
 */
public final class GallerySnapshot {

    private GallerySnapshot() {
    }

    /** Build a sanitized gallery snapshot; returns null when nothing usable is present. */
    public static MetaV2.Gallery build(Long mediaId, String serverId, Long albumId,
            String albumName, String description, Boolean isFavorite, Long dateTakenMs,
            Long mixedDateTimeMs, Integer width, Integer height, Integer localFlag,
            long fallbackDateMs) {
        MetaV2.Gallery g = new MetaV2.Gallery();
        if (mediaId != null && mediaId >= 0L) g.mediaId = mediaId;
        g.serverId = trimUtf8(serverId, 128);
        if (albumId != null && albumId >= 0L) g.albumId = albumId;
        g.albumName = trimUtf8(albumName, 256);
        g.description = trimUtf8(description, 2048);
        if (isFavorite != null) g.isFavorite = isFavorite;
        long taken = dateTakenMs == null ? 0L : dateTakenMs;
        long mixed = mixedDateTimeMs == null ? 0L : mixedDateTimeMs;
        if (taken <= 0L && mixed > 0L) taken = mixed;
        if (mixed <= 0L && taken > 0L) mixed = taken;
        if (taken <= 0L && CaptureTimePriority.plausible(fallbackDateMs)) {
            taken = fallbackDateMs;
            mixed = fallbackDateMs;
        }
        if (taken > 0L && CaptureTimePriority.plausible(taken)) g.dateTakenMs = taken;
        if (mixed > 0L && CaptureTimePriority.plausible(mixed)) g.mixedDateTimeMs = mixed;
        if (width != null && width >= 0) g.width = width;
        if (height != null && height >= 0) g.height = height;
        if (localFlag != null) g.localFlag = localFlag;
        return g.isEmpty() ? null : g;
    }

    /** Build from a column map (cursor or reflected row); missing keys are ignored. */
    public static MetaV2.Gallery fromRow(Map<String, Object> row, long fallbackDateMs, String rowId) {
        if (row == null) {
            Long id = parseLong(rowId);
            return build(id, null, null, null, null, null, null, null, null, null, null,
                    fallbackDateMs);
        }
        Long mediaId = parseLong(row.get("_id"));
        if (mediaId == null) mediaId = parseLong(rowId);
        return build(mediaId,
                asString(row.get("serverId")),
                parseLong(row.get("albumId")),
                asString(row.get("albumName")),
                asString(row.get("description")),
                asBoolean(row.get("isFavorite")),
                parseLong(row.get("dateTaken")),
                parseLong(row.get("mixedDateTime")),
                parseInt(row.get("width")),
                parseInt(row.get("height")),
                parseInt(row.get("localFlag")),
                fallbackDateMs);
    }

    /** Overlay a fallback date on an existing snapshot (for rows that carry no date columns). */
    public static MetaV2.Gallery withDate(MetaV2.Gallery g, long dateMs) {
        if (g == null) return build(null, null, null, null, null, null, null, null, null, null,
                null, dateMs);
        if (g.dateTakenMs == null && g.mixedDateTimeMs == null
                && CaptureTimePriority.plausible(dateMs)) {
            g.dateTakenMs = dateMs;
            g.mixedDateTimeMs = dateMs;
        }
        return g.isEmpty() ? null : g;
    }

    public static Long parseLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof Boolean) return ((Boolean) v) ? 1L : 0L;
        try {
            String s = String.valueOf(v).trim();
            if (s.isEmpty()) return null;
            return Long.parseLong(s);
        } catch (RuntimeException e) {
            return null;
        }
    }

    public static Integer parseInt(Object v) {
        Long l = parseLong(v);
        if (l == null || l < Integer.MIN_VALUE || l > Integer.MAX_VALUE) return null;
        return l.intValue();
    }

    public static Boolean asBoolean(Object v) {
        if (v == null) return null;
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).longValue() != 0L;
        String s = String.valueOf(v).trim().toLowerCase(Locale.US);
        if ("true".equals(s) || "1".equals(s)) return Boolean.TRUE;
        if ("false".equals(s) || "0".equals(s)) return Boolean.FALSE;
        return null;
    }

    private static String asString(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v);
        return s.isEmpty() ? null : s;
    }

    /** Truncate to a UTF-8 byte budget without splitting a code point; empty becomes null. */
    static String trimUtf8(String value, int maxBytes) {
        if (value == null || value.isEmpty()) return null;
        String s = value.trim();
        if (s.isEmpty()) return null;
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) return s;
        int end = s.length();
        while (end > 0 && s.substring(0, end).getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            end--;
        }
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) end--;
        String cut = s.substring(0, end);
        return cut.isEmpty() ? null : cut;
    }
}
