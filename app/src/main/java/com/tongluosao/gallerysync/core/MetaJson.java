package com.tongluosao.gallerysync.core;

/** Canonical metadata JSON escaping shared by every mgs-meta writer (spec 4.1). */
public final class MetaJson {

    private MetaJson() {
    }

    /**
     * Escape a string value: only quot, backslash and control characters are escaped
     * (as hex escape); everything else (non-ASCII stays raw UTF-8).
     */
    public static void appendString(StringBuilder out, String value) {
        if (value == null) {
            out.append("null");
            return;
        }
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                default:
                    if (c < 0x20) {
                        out.append(String.format(java.util.Locale.US, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        out.append('"');
    }

    /** Compact number formatting shared with C++ json_lite (integral -> integer, else shortest double). */
    public static String formatNumber(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            return "0";
        }
        if (d == Math.rint(d) && Math.abs(d) < 9.007199254740992E15) {
            long l = (long) d;
            if (l == 0L) return "0";
            return Long.toString(l);
        }
        String s = Double.toString(d);
        // Normalise Java's "1.0E-4" style to a plain JSON exponent form.
        return s.replace("E", "e");
    }
}
