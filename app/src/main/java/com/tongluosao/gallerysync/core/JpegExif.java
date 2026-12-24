package com.tongluosao.gallerysync.core;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Pure-Java JPEG APP1 EXIF image reader/writer used by the builder and the restore path.
 * Keeps everything outside the EXIF APP1 segment (JFIF/APP0, XMP, ICC, scan data) byte-identical,
 * and preserves unknown EXIF tags + the IFD1 thumbnail when rewriting (spec 3.1 / 10.3).
 */
final class JpegExif {

    // IFD0 tags
    static final int TAG_IMAGE_DESCRIPTION = 0x010E;
    static final int TAG_MAKE = 0x010F;
    static final int TAG_MODEL = 0x0110;
    static final int TAG_ORIENTATION = 0x0112;
    static final int TAG_X_RESOLUTION = 0x011A;
    static final int TAG_Y_RESOLUTION = 0x011B;
    static final int TAG_RESOLUTION_UNIT = 0x0128;
    static final int TAG_SOFTWARE = 0x0131;
    static final int TAG_DATE_TIME = 0x0132;
    static final int TAG_ARTIST = 0x013B;
    static final int TAG_COPYRIGHT = 0x8298;
    // Exif IFD tags
    static final int TAG_EXPOSURE_TIME = 0x829A;
    static final int TAG_F_NUMBER = 0x829D;
    static final int TAG_EXPOSURE_PROGRAM = 0x8822;
    static final int TAG_ISO = 0x8827;
    static final int TAG_DATE_TIME_ORIGINAL = 0x9003;
    static final int TAG_DATE_TIME_DIGITIZED = 0x9004;
    static final int TAG_OFFSET_TIME = 0x9010;
    static final int TAG_OFFSET_TIME_ORIGINAL = 0x9011;
    static final int TAG_OFFSET_TIME_DIGITIZED = 0x9012;
    static final int TAG_FLASH = 0x9209;
    static final int TAG_FOCAL_LENGTH = 0x920A;
    static final int TAG_METERING_MODE = 0x9207;
    static final int TAG_LIGHT_SOURCE = 0x9208;
    static final int TAG_EXPOSURE_BIAS = 0x9204;
    static final int TAG_SUBSEC_TIME = 0x9290;
    static final int TAG_SUBSEC_TIME_ORIGINAL = 0x9291;
    static final int TAG_SUBSEC_TIME_DIGITIZED = 0x9292;
    static final int TAG_USER_COMMENT = 0x9286;
    static final int TAG_WHITE_BALANCE = 0xA403;
    static final int TAG_FOCAL_LENGTH_35 = 0xA405;
    static final int TAG_LENS_SPECIFICATION = 0xA432;
    static final int TAG_LENS_MAKE = 0xA433;
    static final int TAG_LENS_MODEL = 0xA434;
    static final int TAG_GPS_INFO = 0x8825;
    static final int TAG_EXIF_IFD = 0x8769;

    private JpegExif() {
    }

    static final class Header {
        int width;
        int height;
        int orientation;
        MetaV2.Exif tags = new MetaV2.Exif();
    }

    static final class ReadResult {
        Header header = new Header();
        boolean isJpeg;
        boolean hasExif;
        int app1Offset = -1;
        int app1End = -1;
        byte[] tiff;
        boolean littleEndian;
        boolean valid;
    }

    static boolean isJpeg(byte[] d) {
        return d != null && d.length >= 4 && (d[0] & 0xff) == 0xFF && (d[1] & 0xff) == 0xD8;
    }

    /** Parse a JPEG header: dimensions (SOF), orientation and whitelist EXIF tags. */
    static Header read(byte[] data) {
        ReadResult r = parse(data);
        return r.isJpeg ? r.header : null;
    }

    /** Read just the SOF dimensions; null when not JPEG or no SOF. */
    static int[] readSofDimensions(byte[] data) {
        ReadResult r = parse(data);
        if (!r.isJpeg || r.header.width <= 0 || r.header.height <= 0) return null;
        return new int[]{r.header.width, r.header.height};
    }

    /** Parse only a raw TIFF/EXIF block (DNG, PNG eXIf, HEIC Exif item) into whitelist tags. */
    static MetaV2.Exif readTiffTags(byte[] tiff) {
        if (tiff == null || tiff.length < 8) return null;
        ReadResult r = new ReadResult();
        r.tiff = tiff;
        if (!parseTiff(r) || r.header.tags == null
                || (r.header.tags.strings.isEmpty() && r.header.tags.ints.isEmpty()
                        && r.header.tags.numbers.isEmpty()
                        && r.header.tags.gpsStrings.isEmpty()
                        && r.header.tags.gpsNumbers.isEmpty())) {
            return null;
        }
        return r.header.tags;
    }

    /** Detailed parse used by the writer: segment location + raw TIFF block. */
    static ReadResult parse(byte[] data) {
        ReadResult out = new ReadResult();
        if (!isJpeg(data)) {
            return out;
        }
        out.isJpeg = true;
        int pos = 2;
        while (pos + 4 <= data.length) {
            if ((data[pos] & 0xff) != 0xFF) break;
            int marker = data[pos + 1] & 0xff;
            if (marker == 0xFF) { // fill byte
                pos++;
                continue;
            }
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                pos += 2;
                continue;
            }
            if (marker == 0xDA || marker == 0xD9) break;
            int length = ((data[pos + 2] & 0xff) << 8) | (data[pos + 3] & 0xff);
            if (length < 2 || pos + 2 + length > data.length) break;
            int segStart = pos + 2;
            int segEnd = segStart + length;
            if (out.app1Offset < 0 && marker == 0xE1 && length >= 8 && startsWith(data, segStart + 2, "Exif\0\0")) {
                int tiffAt = segStart + 8;
                out.app1Offset = pos;
                out.app1End = segEnd;
                out.tiff = new byte[segEnd - tiffAt];
                System.arraycopy(data, tiffAt, out.tiff, 0, out.tiff.length);
                // APP1 normally precedes SOF. Keep the first EXIF block and continue
                // walking to the dimensions, preserving the TIFF byte order.
                parseTiff(out);
            }
            if (marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                if (length >= 7) {
                    out.header.height = ((data[segStart + 3] & 0xff) << 8) | (data[segStart + 4] & 0xff);
                    out.header.width = ((data[segStart + 5] & 0xff) << 8) | (data[segStart + 6] & 0xff);
                }
            }
            pos = segEnd;
        }
        return out;
    }

    private static boolean parseTiff(ReadResult out) {
        byte[] t = out.tiff;
        if (t == null || t.length < 8) return false;
        boolean le = (t[0] & 0xff) == 'I' && (t[1] & 0xff) == 'I';
        boolean be = (t[0] & 0xff) == 'M' && (t[1] & 0xff) == 'M';
        if (!le && !be) return false;
        if (read16(t, 2, le) != 42) return false;
        out.littleEndian = le;
        long ifd0 = read32(t, 4, le);
        if (ifd0 < 8 || ifd0 + 2 > t.length) return false;
        out.valid = true;
        out.hasExif = true;
        Header h = out.header;
        int n = read16(t, (int) ifd0, le);
        int exifIfd = -1;
        int gpsIfd = -1;
        for (int i = 0; i < n; i++) {
            int base = (int) ifd0 + 2 + i * 12;
            if (base + 12 > t.length) break;
            int tag = read16(t, base, le);
            int type = read16(t, base + 2, le);
            long count = read32(t, base + 4, le);
            if (tag == TAG_EXIF_IFD) {
                exifIfd = (int) read32(t, base + 8, le);
            } else if (tag == TAG_GPS_INFO) {
                gpsIfd = (int) read32(t, base + 8, le);
            } else if (tag == TAG_ORIENTATION) {
                int v = read16(t, base + 8, le);
                if (v >= 1 && v <= 8) h.orientation = v;
            } else {
                readTag(t, base, tag, type, count, le, h.tags);
            }
        }
        if (exifIfd > 0 && exifIfd + 2 <= t.length) {
            int en = read16(t, exifIfd, le);
            for (int i = 0; i < en; i++) {
                int base = exifIfd + 2 + i * 12;
                if (base + 12 > t.length) break;
                readTag(t, base, read16(t, base, le), read16(t, base + 2, le), read32(t, base + 4, le),
                        le, h.tags);
            }
        }
        if (gpsIfd > 0 && gpsIfd + 2 <= t.length) {
            int gn = read16(t, gpsIfd, le);
            for (int i = 0; i < gn; i++) {
                int base = gpsIfd + 2 + i * 12;
                if (base + 12 > t.length) break;
                readGpsTag(t, base, read16(t, base, le), read16(t, base + 2, le),
                        read32(t, base + 4, le), le, h.tags);
            }
        }
        return true;
    }

    private static void readTag(byte[] t, int base, int tag, int type, long count, boolean le,
            MetaV2.Exif exif) {
        String name = nameOf(tag);
        if (name == null || count > 65536) return;
        int size = typeSize(type) * (int) count;
        if (size < 0) return;
        int fmt = formatFor(tag, type, (int) count);
        int valueAt;
        if (size <= 4) {
            valueAt = base + 8;
        } else {
            long off = read32(t, base + 8, le);
            if (off < 0 || off + size > t.length) return;
            valueAt = (int) off;
        }
        if (valueAt + size > t.length) return;
        switch (fmt) {
            case 0: { // ASCII string
                String s = cstr(t, valueAt, (int) count);
                if (s != null) {
                    if (tag == TAG_USER_COMMENT) s = stripUserCommentPrefix(t, valueAt, (int) count);
                    if (!s.isEmpty()) exif.strings.put(name, s);
                }
                break;
            }
            case 1: { // LONG/SHORT int
                if (count >= 1) {
                    long v = type == 3 ? read16(t, valueAt, le) : read32(t, valueAt, le);
                    if (tag == TAG_ISO && count == 2) {
                        exif.ints.put(name, read16(t, valueAt, le));
                    } else {
                        exif.ints.put(name, (int) v);
                    }
                }
                break;
            }
            case 2: { // RATIONAL -> string
                if (count >= 1) {
                    double v = rational(t, valueAt, le, type == 10);
                    exif.numbers.put(name, v);
                    if (tag == TAG_EXPOSURE_TIME) {
                        long num = unsigned32(t, valueAt, le);
                        long den = unsigned32(t, valueAt + 4, le);
                        if (den != 0 && num > 0 && num < den) exif.strings.put(name, "1/" + Math.round((double) den / num));
                        else exif.strings.put(name, fmtNum(v));
                        exif.numbers.remove(name);
                    } else if (tag == TAG_F_NUMBER || tag == TAG_FOCAL_LENGTH) {
                        exif.strings.put(name, fmtNum(v));
                        exif.numbers.remove(name);
                    } else {
                        exif.numbers.put(name, v);
                    }
                }
                break;
            }
            case 3: { // SRATIONAL -> string exposureBias
                if (count >= 1) {
                    int num = (int) read32(t, valueAt, le);
                    int den = (int) read32(t, valueAt + 4, le);
                    if (den != 0) {
                        double v = (double) num / (double) den;
                        if (tag == TAG_EXPOSURE_BIAS) exif.strings.put(name, (v == Math.rint(v)) ? Long.toString((long) v) : fmtNum(v));
                        else exif.numbers.put(name, v);
                    }
                }
                break;
            }
            case 4: { // RATIONAL[] -> "a/b c/d ..."
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < Math.min(count, 8); i++) {
                    if (i > 0) sb.append(' ');
                    long num = unsigned32(t, valueAt + i * 8, le);
                    long den = unsigned32(t, valueAt + i * 8 + 4, le);
                    if (den == 0L) continue;
                    if (den == 1L) sb.append(num); else sb.append(num).append('/').append(den);
                }
                if (sb.length() > 0) exif.strings.put(name, sb.toString());
                break;
            }
            default:
                break;
        }
    }

    private static int formatFor(int tag, int type, int count) {
        switch (tag) {
            case TAG_IMAGE_DESCRIPTION: case TAG_MAKE: case TAG_MODEL: case TAG_SOFTWARE:
            case TAG_DATE_TIME: case TAG_ARTIST: case TAG_COPYRIGHT: case TAG_DATE_TIME_ORIGINAL:
            case TAG_DATE_TIME_DIGITIZED: case TAG_OFFSET_TIME: case TAG_OFFSET_TIME_ORIGINAL:
            case TAG_OFFSET_TIME_DIGITIZED: case TAG_SUBSEC_TIME: case TAG_SUBSEC_TIME_ORIGINAL:
            case TAG_SUBSEC_TIME_DIGITIZED: case TAG_LENS_MAKE: case TAG_LENS_MODEL:
                return type == 2 || type == 7 || type == 1 ? 0 : -1;
            case TAG_USER_COMMENT:
                return 0;
            case TAG_EXPOSURE_TIME: case TAG_F_NUMBER: case TAG_FOCAL_LENGTH:
                return type == 5 ? 2 : -1;
            case TAG_X_RESOLUTION: case TAG_Y_RESOLUTION:
                return type == 5 ? 2 : (type == 3 ? 1 : -1);
            case TAG_FOCAL_LENGTH_35:
                return type == 3 || type == 4 ? 1 : -1;
            case TAG_EXPOSURE_BIAS:
                return type == 10 ? 3 : (type == 5 ? 2 : -1);
            case TAG_ISO: case TAG_EXPOSURE_PROGRAM: case TAG_FLASH: case TAG_METERING_MODE:
            case TAG_LIGHT_SOURCE: case TAG_WHITE_BALANCE: case TAG_RESOLUTION_UNIT:
                return (type == 3 || type == 4) ? 1 : -1;
            case TAG_LENS_SPECIFICATION:
                return type == 5 ? 4 : 0;
            default:
                return -1;
        }
    }

    private static String stripUserCommentPrefix(byte[] t, int at, int count) {
        // EXIF UserComment: 8-byte character code ("ASCII\0\0\0" or "UNICODE\0") then text.
        if (count >= 8) {
            String code = new String(t, at, 8, StandardCharsets.ISO_8859_1);
            if (code.startsWith("ASCII")) {
                return cstr(t, at + 8, count - 8);
            }
            if (code.startsWith("UNICODE")) {
                try {
                    return new String(t, at + 8, count - 8, StandardCharsets.UTF_16BE).replace("\0", "").trim();
                } catch (RuntimeException e) {
                    return "";
                }
            }
            if (code.startsWith("JIS")) {
                return cstr(t, at + 8, count - 8);
            }
        }
        return cstr(t, at, count);
    }

    private static void readGpsTag(byte[] t, int base, int tag, int type, long count, boolean le,
            MetaV2.Exif exif) {
        if (tag < 0 || tag > 31 || count > 65536) return;
        int size = typeSize(type) * (int) count;
        if (size < 0) return;
        int valueAt = size <= 4 ? base + 8 : (int) read32(t, base + 8, le);
        if (valueAt < 0 || valueAt + size > t.length) return;
        if (type == 2) {
            String s = cstr(t, valueAt, (int) count);
            if (s == null || s.isEmpty()) return;
            if (tag == 1) exif.gpsStrings.put("latRef", s);
            else if (tag == 3) exif.gpsStrings.put("lonRef", s);
            else if (tag == 5) exif.gpsStrings.put("altRef", s);
            else if (tag == 7) exif.gpsStrings.put("timestamp", s);
            else if (tag == 8) exif.gpsStrings.put("satellites", s);
            else if (tag == 9) exif.gpsStrings.put("status", s);
            else if (tag == 12) exif.gpsStrings.put("speedRef", s);
            else if (tag == 16) exif.gpsStrings.put("imgDirectionRef", s);
            else if (tag == 18) exif.gpsStrings.put("mapDatum", s);
            else if (tag == 27) exif.gpsStrings.put("processingMethod", s);
            else if (tag == 29) exif.gpsStrings.put("datestamp", s);
            else if (tag == 0) exif.gpsStrings.put("version", s);
            else if (tag == 19) exif.gpsStrings.put("destLatRef", s);
            else if (tag == 21) exif.gpsStrings.put("destLonRef", s);
            else if (tag == 23) exif.gpsStrings.put("destBearingRef", s);
            else if (tag == 25) exif.gpsStrings.put("destDistanceRef", s);
            else if (tag == 28) exif.gpsStrings.put("areaInformation", s);
        } else if (type == 5 && count >= 1) {
            double v = gpsDegrees(t, valueAt, le, (int) count);
            if (tag == 2) {
                exif.gpsNumbers.put("lat", v);
            } else if (tag == 4) {
                exif.gpsNumbers.put("lon", v);
            } else if (tag == 6) {
                double alt = rational(t, valueAt, le, false);
                if ("1".equals(exif.gpsStrings.get("altRef")) || "1".equals(exif.gpsStrings.get("altRef"))) alt = -alt;
                exif.gpsNumbers.put("alt", alt);
            } else if (tag == 11) {
                exif.gpsNumbers.put("dop", rational(t, valueAt, le, false));
            } else if (tag == 13) {
                exif.gpsNumbers.put("speed", rational(t, valueAt, le, false));
            } else if (tag == 15) {
                exif.gpsNumbers.put("track", rational(t, valueAt, le, false));
            } else if (tag == 17) {
                exif.gpsNumbers.put("imgDirection", rational(t, valueAt, le, false));
            } else if (tag == 20) {
                exif.gpsNumbers.put("destLat", rational(t, valueAt, le, false));
            } else if (tag == 22) {
                exif.gpsNumbers.put("destLon", rational(t, valueAt, le, false));
            } else if (tag == 24) {
                exif.gpsNumbers.put("destBearing", rational(t, valueAt, le, false));
            } else if (tag == 26) {
                exif.gpsNumbers.put("destDistance", rational(t, valueAt, le, false));
            } else if (tag == 30) {
                exif.gpsNumbers.put("hPositioningError", rational(t, valueAt, le, false));
            }
        } else if (type == 3 && count == 1) {
            int v = read16(t, valueAt, le);
            if (tag == 10) {
                exif.gpsNumbers.put("measureMode", (double) v);
            }
        }
    }

    private static double gpsDegrees(byte[] t, int at, boolean le, int count) {
        double d = rational(t, at, le, false);
        if (count >= 2) d += rational(t, at + 8, le, false) / 60.0;
        if (count >= 3) d += rational(t, at + 16, le, false) / 3600.0;
        return d;
    }

    private static double rational(byte[] t, int at, boolean le, boolean signed) {
        if (signed) {
            int num = (int) read32(t, at, le);
            int den = (int) read32(t, at + 4, le);
            return den == 0 ? 0.0 : (double) num / (double) den;
        }
        long num = unsigned32(t, at, le);
        long den = unsigned32(t, at + 4, le);
        return den == 0 ? 0.0 : (double) num / (double) den;
    }

    private static String fmtNum(double v) {
        if (v == Math.rint(v)) return Long.toString((long) v);
        String s = Double.toString(v);
        return s;
    }

    private static String cstr(byte[] t, int at, int max) {
        int end = at;
        int lim = Math.min(t.length, at + max);
        while (end < lim && t[end] != 0) end++;
        if (end <= at) return "";
        String s = new String(t, at, end - at, StandardCharsets.US_ASCII);
        // Trim trailing spaces EFIX padding.
        int e = s.length();
        while (e > 0 && (s.charAt(e - 1) == ' ' || s.charAt(e - 1) == '\0')) e--;
        return s.substring(0, e);
    }

    private static String nameOf(int tag) {
        switch (tag) {
            case TAG_IMAGE_DESCRIPTION: return "imageDescription";
            case TAG_MAKE: return "make";
            case TAG_MODEL: return "model";
            case TAG_X_RESOLUTION: return "xResolution";
            case TAG_Y_RESOLUTION: return "yResolution";
            case TAG_RESOLUTION_UNIT: return "resolutionUnit";
            case TAG_SOFTWARE: return "software";
            case TAG_DATE_TIME: return "dateTime";
            case TAG_ARTIST: return "artist";
            case TAG_COPYRIGHT: return "copyright";
            case TAG_EXPOSURE_TIME: return "exposureTime";
            case TAG_F_NUMBER: return "fNumber";
            case TAG_EXPOSURE_PROGRAM: return "exposureProgram";
            case TAG_ISO: return "iso";
            case TAG_DATE_TIME_ORIGINAL: return "dateTimeOriginal";
            case TAG_DATE_TIME_DIGITIZED: return "dateTimeDigitized";
            case TAG_OFFSET_TIME: return "offsetTime";
            case TAG_OFFSET_TIME_ORIGINAL: return "offsetTimeOriginal";
            case TAG_OFFSET_TIME_DIGITIZED: return "offsetTimeDigitized";
            case TAG_FLASH: return "flash";
            case TAG_FOCAL_LENGTH: return "focalLength";
            case TAG_METERING_MODE: return "meteringMode";
            case TAG_LIGHT_SOURCE: return "lightSource";
            case TAG_EXPOSURE_BIAS: return "exposureBias";
            case TAG_SUBSEC_TIME: return "subsecTime";
            case TAG_SUBSEC_TIME_ORIGINAL: return "subsecTimeOriginal";
            case TAG_SUBSEC_TIME_DIGITIZED: return "subsecTimeDigitized";
            case TAG_USER_COMMENT: return "userComment";
            case TAG_WHITE_BALANCE: return "whiteBalance";
            case TAG_FOCAL_LENGTH_35: return "focalLength35";
            case TAG_LENS_SPECIFICATION: return "lensSpecification";
            case TAG_LENS_MAKE: return "lensMake";
            case TAG_LENS_MODEL: return "lensModel";
            default: return null;
        }
    }

    static int typeSize(int type) {
        switch (type) {
            case 1: case 2: case 6: case 7: return 1;
            case 3: case 8: return 2;
            case 4: case 9: case 11: return 4;
            case 5: case 10: case 12: return 8;
            default: return 0;
        }
    }

    private static boolean startsWith(byte[] data, int at, String marker) {
        if (at < 0 || at + marker.length() > data.length) return false;
        for (int i = 0; i < marker.length(); i++) {
            if ((data[at + i] & 0xff) != (marker.charAt(i) & 0xff)) return false;
        }
        return true;
    }

    private static int read16(byte[] d, int at, boolean le) {
        int a = d[at] & 0xff;
        int b = d[at + 1] & 0xff;
        return le ? (a | (b << 8)) : ((a << 8) | b);
    }

    private static long read32(byte[] d, int at, boolean le) {
        long a = d[at] & 0xff;
        long b = d[at + 1] & 0xff;
        long c = d[at + 2] & 0xff;
        long e = d[at + 3] & 0xff;
        return le ? (a | (b << 8) | (c << 16) | (e << 24)) : ((a << 24) | (b << 16) | (c << 8) | e);
    }

    private static long unsigned32(byte[] d, int at, boolean le) {
        return read32(d, at, le) & 0xFFFFFFFFL;
    }
}
