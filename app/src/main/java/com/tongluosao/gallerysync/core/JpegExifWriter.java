package com.tongluosao.gallerysync.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Writes the mgs-meta/2 EXIF whitelist back into a downloaded JPEG original (spec 10.3).
 *
 * <p>Strategy: parse the existing EXIF APP1, merge the sidecar's whitelist tags into the
 * existing IFD0/ExifIFD/GPS IFD (unknown tags, IFD1 thumbnail and all other segments such as
 * JFIF/XMP/ICC/scan data are kept byte-identical), rebuild the TIFF block, then stage a copy
 * next to the file (.<name>.mgs-metadata-tmp-<tid>) and atomically rename it over the target.
 * The original file is never modified in place.
 */
public final class JpegExifWriter implements MetaRestore.ExifWriter {

    public static final String APPLIED = "APPLIED";
    public static final String NOOP = "NOOP";
    public static final String NOT_SUPPORTED = "NOT_SUPPORTED";
    public static final String FAILED = "FAILED";

    @Override
    public String write(File file, MetaV2.Exif exif) {
        if (file == null || !file.isFile()) return FAILED;
        String lower = file.getName().toLowerCase(Locale.ROOT);
        if (!(lower.endsWith(".jpg") || lower.endsWith(".jpeg"))) {
            return NOT_SUPPORTED;
        }
        if (exif == null) return NOOP;
        byte[] data;
        try {
            data = readFile(file, 256 * 1024 * 1024);
        } catch (IOException e) {
            return FAILED;
        }
        if (data == null || !JpegExif.isJpeg(data)) return FAILED;
        JpegExif.ReadResult parsed;
        try {
            parsed = JpegExif.parse(data);
        } catch (RuntimeException e) {
            return FAILED;
        }
        if (!parsed.isJpeg) return FAILED;
        ExifTiff tiff;
        byte[] app1;
        try {
            if (parsed.hasExif && parsed.tiff != null && parsed.tiff.length >= 8) {
                tiff = ExifTiff.parse(parsed.tiff, parsed.littleEndian);
                if (tiff == null) return FAILED; // corrupt EXIF: never rebuild blindly
            } else {
                tiff = ExifTiff.create();
            }
            if (!tiff.merge(exif)) {
                return NOOP;
            }
            byte[] newTiff = tiff.serialize();
            if (newTiff == null || newTiff.length + 8 > 0xFFFD) return FAILED;
            app1 = buildApp1(tiff);
        } catch (RuntimeException e) {
            return FAILED;
        }
        byte[] output;
        if (parsed.hasExif && parsed.app1Offset >= 0) {
            output = new byte[data.length - (parsed.app1End - parsed.app1Offset) + app1.length];
            System.arraycopy(data, 0, output, 0, parsed.app1Offset);
            System.arraycopy(app1, 0, output, parsed.app1Offset, app1.length);
            System.arraycopy(data, parsed.app1End, output, parsed.app1Offset + app1.length,
                    data.length - parsed.app1End);
        } else {
            int at = insertionPoint(data);
            output = new byte[data.length + app1.length];
            System.arraycopy(data, 0, output, 0, at);
            System.arraycopy(app1, 0, output, at, app1.length);
            System.arraycopy(data, at, output, at + app1.length, data.length - at);
        }
        File tmp = new File(file.getParentFile(),
                "." + file.getName() + ".mgs-metadata-tmp-" + Long.toHexString(Thread.currentThread().getId()));
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(output);
            out.getFD().sync();
        } catch (IOException e) {
            tmp.delete();
            return FAILED;
        }
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicFailed) {
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                tmp.delete();
                return FAILED;
            }
        }
        return APPLIED;
    }

    private static byte[] buildApp1(ExifTiff tiff) {
        byte[] payload = tiff.serialize();
        if (payload == null) return new byte[0];
        // APP1 length counts itself: 2 (length) + 6 ("Exif\0\0") + payload.
        int len = payload.length + 8;
        byte[] out = new byte[2 + len];
        int p = 0;
        out[p++] = (byte) 0xFF;
        out[p++] = (byte) 0xE1;
        out[p++] = (byte) (len >> 8);
        out[p++] = (byte) len;
        out[p++] = 'E'; out[p++] = 'x'; out[p++] = 'i'; out[p++] = 'f'; out[p++] = 0; out[p++] = 0;
        System.arraycopy(payload, 0, out, p, payload.length);
        return out;
    }

    private static int insertionPoint(byte[] data) {
        int pos = 2;
        while (pos + 4 <= data.length && (data[pos] & 0xff) == 0xFF) {
            int marker = data[pos + 1] & 0xff;
            if (marker == 0xE0 || (marker >= 0xE1 && marker <= 0xEF)) {
                int len = ((data[pos + 2] & 0xff) << 8) | (data[pos + 3] & 0xff);
                if (len < 2 || pos + 2 + len > data.length) break;
                pos += 2 + len;
                continue;
            }
            break;
        }
        return pos;
    }

    private static byte[] readFile(File file, int max) throws IOException {
        long len = file.length();
        if (len < 0 || len > max) return null;
        byte[] out = new byte[(int) len];
        try (InputStream in = new FileInputStream(file)) {
            int off = 0;
            while (off < out.length) {
                int n = in.read(out, off, out.length - off);
                if (n < 0) break;
                off += n;
            }
            if (off != out.length) return null;
        }
        return out;
    }

    // ------------------------------------------------------------------ TIFF model

    /** One IFD entry: tag, type, count, raw value bytes. */
    static final class Entry {
        int tag;
        int type;
        int count;
        byte[] data;

        Entry(int tag, int type, int count, byte[] data) {
            this.tag = tag;
            this.type = type;
            this.count = count;
            this.data = data;
        }
    }

    static final class ExifTiff {
        boolean littleEndian;
        List<Entry> ifd0 = new ArrayList<>();
        List<Entry> exifIfd = new ArrayList<>();
        List<Entry> gpsIfd = new ArrayList<>();
        byte[] thumbnailJpeg;
        int thumbnailOffsetFieldOffset = -1;
        byte thumbnailOffsetBytes[] = null;
        int thumbnailLength;

        static ExifTiff create() {
            ExifTiff t = new ExifTiff();
            t.littleEndian = false;
            return t;
        }

        static ExifTiff parse(byte[] t, boolean le) {
            if (t == null || t.length < 8) return null;
            boolean l = (t[0] & 0xff) == 'I' && (t[1] & 0xff) == 'I';
            boolean b = (t[0] & 0xff) == 'M' && (t[1] & 0xff) == 'M';
            if (!l && !b) return null;
            if (read16(t, 2, l) != 42) return null;
            ExifTiff out = new ExifTiff();
            out.littleEndian = l;
            long ifd0Off = read32(t, 4, l);
            if (ifd0Off < 8 || ifd0Off + 2 > t.length) return null;
            out.ifd0 = readIfd(t, (int) ifd0Off, l, null);
            if (out.ifd0 == null) return null;
            // IFD1 thumbnail chain
            try {
                int n = read16(t, (int) ifd0Off, l);
                int nextAt = (int) ifd0Off + 2 + n * 12;
                if (nextAt + 4 <= t.length) {
                    long ifd1Off = read32(t, nextAt, l);
                    if (ifd1Off > 0 && ifd1Off + 2 <= t.length) {
                        List<Entry> ifd1 = readIfd(t, (int) ifd1Off, l, null);
                        if (ifd1 != null) {
                            for (Entry e : ifd1) {
                                if (e.tag == 0x0201 && e.count == 1) {
                                    long off = read32(e.data, 0, l);
                                    for (Entry l2 : ifd1) {
                                        if (l2.tag == 0x0202 && l2.count == 1) {
                                            long len = read32(l2.data, 0, l);
                                            if (off >= 0 && len >= 0 && off + len <= t.length) {
                                                out.thumbnailJpeg = new byte[(int) len];
                                                System.arraycopy(t, (int) off, out.thumbnailJpeg, 0, (int) len);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (RuntimeException ignore) {
                // thumbnail is best-effort
            }
            // Exif IFD and GPS IFD pointers live in ifd0
            for (Entry e : out.ifd0) {
                if (e.tag == JpegExif.TAG_EXIF_IFD && e.count == 1) {
                    long off = read32(e.data, 0, l);
                    if (off > 0 && off + 2 <= t.length) {
                        out.exifIfd = readIfd(t, (int) off, l, null);
                        if (out.exifIfd == null) return null;
                    }
                } else if (e.tag == JpegExif.TAG_GPS_INFO && e.count == 1) {
                    long off = read32(e.data, 0, l);
                    if (off > 0 && off + 2 <= t.length) {
                        out.gpsIfd = readIfd(t, (int) off, l, null);
                        if (out.gpsIfd == null) return null;
                    }
                }
            }
            return out;
        }

        private static List<Entry> readIfd(byte[] t, int off, boolean le, Object unused) {
            if (off + 2 > t.length) return null;
            int n = read16(t, off, le);
            List<Entry> out = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                int base = off + 2 + i * 12;
                if (base + 12 > t.length) return null;
                int tag = read16(t, base, le);
                int type = read16(t, base + 2, le);
                long count = read32(t, base + 4, le);
                int size = JpegExif.typeSize(type) * (int) Math.min(count, 1 << 20);
                if (count > 1 << 20 || size < 0) return null;
                byte[] data = new byte[size];
                if (size <= 4) {
                    System.arraycopy(t, base + 8, data, 0, size);
                } else {
                    long valOff = read32(t, base + 8, le);
                    if (valOff < 0 || valOff + size > t.length) return null;
                    System.arraycopy(t, (int) valOff, data, 0, size);
                }
                out.add(new Entry(tag, type, (int) count, data));
            }
            return out;
        }

        /** Merge sidecar whitelist values into the IFD lists; true if anything changed. */
        boolean merge(MetaV2.Exif exif) {
            boolean changed = false;
            for (Map.Entry<String, String> e : exif.strings.entrySet()) {
                int tag = tagOfString(e.getKey());
                if (tag < 0) continue;
                String value = e.getValue();
                if (value == null) continue;
                changed |= setAscii(tag, value, e.getKey());
            }
            for (Map.Entry<String, Integer> e : exif.ints.entrySet()) {
                int tag = tagOfInt(e.getKey());
                if (tag < 0) continue;
                changed |= setShort(tag, e.getValue());
            }
            for (Map.Entry<String, Double> e : exif.numbers.entrySet()) {
                int tag = tagOfNumber(e.getKey());
                if (tag < 0) continue;
                changed |= setRational(tag, e.getValue());
            }
            changed |= mergeGps(exif);
            return changed;
        }

        private boolean mergeGps(MetaV2.Exif exif) {
            boolean changed = false;
            Double lat = exif.gpsNumbers.get("lat");
            Double lon = exif.gpsNumbers.get("lon");
            if (lat != null || lon != null) {
                if (lat != null) {
                    changed |= setGpsDegrees(2, absDegrees(lat));
                    changed |= setGpsAscii(1, lat < 0 ? "S" : "N");
                }
                if (lon != null) {
                    changed |= setGpsDegrees(4, absDegrees(lon));
                    changed |= setGpsAscii(3, lon < 0 ? "W" : "E");
                }
            }
            if (exif.gpsNumbers.containsKey("alt")) {
                Double alt = exif.gpsNumbers.get("alt");
                changed |= setGpsRational(6, alt == null ? 0.0 : Math.abs(alt));
                changed |= setGpsAscii(5, alt != null && alt < 0 ? "1" : "0");
            }
            changed |= copyGpsNumber(exif, "dop", 11);
            changed |= copyGpsNumber(exif, "speed", 13);
            changed |= copyGpsNumber(exif, "track", 15);
            changed |= copyGpsNumber(exif, "imgDirection", 17);
            changed |= copyGpsNumber(exif, "measureMode", 10);
            changed |= copyGpsNumber(exif, "hPositioningError", 30);
            if (exif.gpsStrings.containsKey("timestamp")) changed |= setGpsAscii(7, exif.gpsStrings.get("timestamp"));
            if (exif.gpsStrings.containsKey("datestamp")) changed |= setGpsAscii(29, exif.gpsStrings.get("datestamp"));
            if (exif.gpsStrings.containsKey("processingMethod")) changed |= setGpsAscii(27, exif.gpsStrings.get("processingMethod"));
            if (exif.gpsStrings.containsKey("mapDatum")) changed |= setGpsAscii(18, exif.gpsStrings.get("mapDatum"));
            if (exif.gpsStrings.containsKey("satellites")) changed |= setGpsAscii(8, exif.gpsStrings.get("satellites"));
            if (exif.gpsStrings.containsKey("status")) changed |= setGpsAscii(9, exif.gpsStrings.get("status"));
            if (exif.gpsStrings.containsKey("version")) changed |= setGpsAscii(0, exif.gpsStrings.get("version"));
            return changed;
        }

        private boolean copyGpsNumber(MetaV2.Exif exif, String key, int tag) {
            Double v = exif.gpsNumbers.get(key);
            if (v == null) return false;
            if (tag == 10) {
                // measureMode is GPSMeasureMode (BYTE in real files, SHORT is also tolerated by readers)
                byte[] raw = new byte[2];
                put16(raw, 0, (int) Math.round(v), littleEndian);
                return put(GPS, new Entry(10, 3, 1, raw), true);
            }
            return setGpsRational(tag, v);
        }

        private static double[] absDegrees(double deg) {
            double a = Math.abs(deg);
            double d = Math.floor(a);
            double mFull = (a - d) * 60.0;
            double m = Math.floor(mFull);
            double s = (mFull - m) * 60.0;
            return new double[]{d, m, s};
        }

        private static final int IFD0 = 0;
        private static final int EXIF = 1;
        private static final int GPS = 2;

        private List<Entry> list(int which) {
            return which == IFD0 ? ifd0 : (which == EXIF ? exifIfd : gpsIfd);
        }

        private boolean setAscii(int tag, String value, String key) {
            int which = ifdOf(tag);
            String s = value;
            if ("userComment".equals(key) && !s.startsWith("ASCII")) {
                s = "ASCII\0\0\0" + s;
            }
            byte[] raw = (s + "\0").getBytes(StandardCharsets.US_ASCII);
            if (raw.length > 4096) return false;
            return put(which, new Entry(tag, 2, raw.length, raw), false);
        }

        private boolean setShort(int tag, int value) {
            int which = ifdOf(tag);
            byte[] raw = new byte[2];
            put16(raw, 0, value, littleEndian);
            return put(which, new Entry(tag, 3, 1, raw), true);
        }

        private boolean setRational(int tag, double value) {
            int which = ifdOf(tag);
            byte[] raw = new byte[8];
            long num;
            long den = 10000;
            if (value == Math.rint(value)) {
                num = (long) value;
                den = 1;
            } else {
                num = Math.round(value * 10000.0);
            }
            int type = (tag == JpegExif.TAG_EXPOSURE_BIAS) ? 10 : 5;
            if (type == 10) {
                put32(raw, 0, num, littleEndian);
                put32(raw, 4, den, littleEndian);
            } else {
                put32(raw, 0, num, littleEndian);
                put32(raw, 4, den, littleEndian);
            }
            return put(which, new Entry(tag, type, 1, raw), true);
        }

        private boolean put(int which, Entry entry, boolean numeric) {
            List<Entry> list = list(which);
            if (list == null) {
                list = new ArrayList<>();
                if (which == EXIF) {
                    exifIfd = list;
                } else if (which == GPS) {
                    gpsIfd = list;
                } else {
                    return false;
                }
            }
            // create()/parse() initialize the sub-IFD lists eagerly (empty), so the
            // ExifIFD/GPS pointer must be ensured whenever a tag is written, not only
            // when the list is first allocated. Without the pointer the written tags
            // are unreachable for readers (fixed in t10).
            if (which == EXIF) {
                ensurePointer(ifd0, JpegExif.TAG_EXIF_IFD);
            } else if (which == GPS) {
                ensurePointer(ifd0, JpegExif.TAG_GPS_INFO);
            }
            for (int i = 0; i < list.size(); i++) {
                Entry e = list.get(i);
                if (e.tag == entry.tag) {
                    if (java.util.Arrays.equals(e.data, entry.data) && e.type == entry.type) {
                        return false;
                    }
                    // never overwrite an existing tag with a different type in a corrupt file
                    if (e.type != entry.type && !(numeric && (e.type == 3 || e.type == 4))) {
                        return false;
                    }
                    list.set(i, entry);
                    return true;
                }
            }
            list.add(entry);
            return true;
        }

        private static void ensurePointer(List<Entry> ifd0, int tag) {
            for (Entry e : ifd0) {
                if (e.tag == tag) return;
            }
            ifd0.add(new Entry(tag, 4, 1, new byte[4]));
        }

        private boolean setGpsAscii(int tag, String value) {
            byte[] raw = (value + "\0").getBytes(StandardCharsets.US_ASCII);
            return put(GPS, new Entry(tag, 2, raw.length, raw), false);
        }

        private void ensureGps() {
            if (gpsIfd == null) {
                gpsIfd = new ArrayList<>();
                ensurePointer(ifd0, JpegExif.TAG_GPS_INFO);
            }
        }

        /** GPS DMS coordinate: three RATIONALs (degrees, minutes, seconds). */
        private boolean setGpsDegrees(int tag, double[] dms) {
            ensureGps();
            byte[] raw = new byte[24];
            long[] dens = {1L, 1L, 1000L};
            for (int i = 0; i < 3; i++) {
                double v = dms[i];
                long num = i == 0 ? (long) v : Math.round(v * dens[i]);
                put32(raw, i * 8, num, littleEndian);
                put32(raw, i * 8 + 4, dens[i], littleEndian);
            }
            return put(GPS, new Entry(tag, 5, 3, raw), true);
        }

        /** GPS single RATIONAL (alt, speed, ...). */
        private boolean setGpsRational(int tag, double value) {
            ensureGps();
            byte[] raw = new byte[8];
            boolean integral = value == Math.rint(value);
            put32(raw, 0, integral ? (long) value : Math.round(value * 10000.0), littleEndian);
            put32(raw, 4, integral ? 1L : 10000L, littleEndian);
            return put(GPS, new Entry(tag, 5, 1, raw), true);
        }

        private static int ifdOf(int tag) {
            switch (tag) {
                case JpegExif.TAG_EXPOSURE_TIME: case JpegExif.TAG_F_NUMBER:
                case JpegExif.TAG_EXPOSURE_PROGRAM: case JpegExif.TAG_ISO:
                case JpegExif.TAG_DATE_TIME_ORIGINAL: case JpegExif.TAG_DATE_TIME_DIGITIZED:
                case JpegExif.TAG_OFFSET_TIME: case JpegExif.TAG_OFFSET_TIME_ORIGINAL:
                case JpegExif.TAG_OFFSET_TIME_DIGITIZED: case JpegExif.TAG_FLASH:
                case JpegExif.TAG_FOCAL_LENGTH: case JpegExif.TAG_METERING_MODE:
                case JpegExif.TAG_LIGHT_SOURCE: case JpegExif.TAG_EXPOSURE_BIAS:
                case JpegExif.TAG_SUBSEC_TIME: case JpegExif.TAG_SUBSEC_TIME_ORIGINAL:
                case JpegExif.TAG_SUBSEC_TIME_DIGITIZED: case JpegExif.TAG_USER_COMMENT:
                case JpegExif.TAG_WHITE_BALANCE: case JpegExif.TAG_FOCAL_LENGTH_35:
                case JpegExif.TAG_LENS_SPECIFICATION: case JpegExif.TAG_LENS_MAKE:
                case JpegExif.TAG_LENS_MODEL:
                    return EXIF;
                default:
                    return IFD0;
            }
        }

        private static int tagOfString(String key) {
            switch (key) {
                case "imageDescription": return JpegExif.TAG_IMAGE_DESCRIPTION;
                case "make": return JpegExif.TAG_MAKE;
                case "model": return JpegExif.TAG_MODEL;
                case "software": return JpegExif.TAG_SOFTWARE;
                case "dateTime": return JpegExif.TAG_DATE_TIME;
                case "artist": return JpegExif.TAG_ARTIST;
                case "copyright": return JpegExif.TAG_COPYRIGHT;
                case "dateTimeOriginal": return JpegExif.TAG_DATE_TIME_ORIGINAL;
                case "dateTimeDigitized": return JpegExif.TAG_DATE_TIME_DIGITIZED;
                case "offsetTime": return JpegExif.TAG_OFFSET_TIME;
                case "offsetTimeOriginal": return JpegExif.TAG_OFFSET_TIME_ORIGINAL;
                case "offsetTimeDigitized": return JpegExif.TAG_OFFSET_TIME_DIGITIZED;
                case "subsecTime": return JpegExif.TAG_SUBSEC_TIME;
                case "subsecTimeOriginal": return JpegExif.TAG_SUBSEC_TIME_ORIGINAL;
                case "subsecTimeDigitized": return JpegExif.TAG_SUBSEC_TIME_DIGITIZED;
                case "userComment": return JpegExif.TAG_USER_COMMENT;
                case "lensMake": return JpegExif.TAG_LENS_MAKE;
                case "lensModel": return JpegExif.TAG_LENS_MODEL;
                case "lensSpecification": return JpegExif.TAG_LENS_SPECIFICATION;
                default: return -1;
            }
        }

        private static int tagOfInt(String key) {
            switch (key) {
                case "orientation": return JpegExif.TAG_ORIENTATION;
                case "iso": return JpegExif.TAG_ISO;
                case "exposureProgram": return JpegExif.TAG_EXPOSURE_PROGRAM;
                case "meteringMode": return JpegExif.TAG_METERING_MODE;
                case "flash": return JpegExif.TAG_FLASH;
                case "whiteBalance": return JpegExif.TAG_WHITE_BALANCE;
                case "lightSource": return JpegExif.TAG_LIGHT_SOURCE;
                case "focalLength35": return JpegExif.TAG_FOCAL_LENGTH_35;
                case "resolutionUnit": return JpegExif.TAG_RESOLUTION_UNIT;
                default: return -1;
            }
        }

        private static int tagOfNumber(String key) {
            switch (key) {
                case "xResolution": return JpegExif.TAG_X_RESOLUTION;
                case "yResolution": return JpegExif.TAG_Y_RESOLUTION;
                case "exposureTime": return JpegExif.TAG_EXPOSURE_TIME;
                case "fNumber": return JpegExif.TAG_F_NUMBER;
                case "focalLength": return JpegExif.TAG_FOCAL_LENGTH;
                case "exposureBias": return JpegExif.TAG_EXPOSURE_BIAS;
                default: return -1;
            }
        }

        /** Serialize: header + IFD0 + ExifIFD + GPS IFD + optional IFD1 thumbnail. */
        byte[] serialize() {
            boolean le = littleEndian;
            if (ifd0 != null && ifd0.size() > 65535) return null;
            // Layout: header(8) | IFD0 | ExifIFD | GPS IFD | values... | IFD1 (optional)
            int ifd0Size = 2 + ifd0.size() * 12 + 4;
            int exifSize = exifIfd == null ? 0 : 2 + exifIfd.size() * 12 + 4;
            int gpsSize = gpsIfd == null ? 0 : 2 + gpsIfd.size() * 12 + 4;
            int ifd0Off = 8;
            int exifOff = ifd0Off + ifd0Size;
            int gpsOff = exifOff + exifSize;
            int valueBase = gpsOff + gpsSize;
            // compute data area sizes
            long valueArea = 0;
            for (Entry e : allEntries()) {
                if (e.data.length > 4) valueArea += (e.data.length + 1) & ~1;
            }
            if (valueArea > Integer.MAX_VALUE) return null;
            int ifd1Off = (int) (valueBase + valueArea);
            boolean hasThumb = thumbnailJpeg != null && thumbnailJpeg.length > 0;
            byte[] tiffOut = new byte[ifd1Off + (hasThumb ? 2 + 2 * 12 + 4 + thumbnailJpeg.length + 8 : 0)];
            // header
            if (le) {
                tiffOut[0] = 'I'; tiffOut[1] = 'I';
            } else {
                tiffOut[0] = 'M'; tiffOut[1] = 'M';
            }
            put16(tiffOut, 2, 42, le);
            put32(tiffOut, 4, ifd0Off, le);
            int valPos = valueBase;
            // IFD0 with pointers patched
            List<Entry> e0 = new ArrayList<>(ifd0);
            if (exifIfd != null) patchPointer(e0, JpegExif.TAG_EXIF_IFD, exifOff, le);
            if (gpsIfd != null) patchPointer(e0, JpegExif.TAG_GPS_INFO, gpsOff, le);
            int[] cursor = new int[]{valPos};
            writeIfd(tiffOut, ifd0Off, e0, le, cursor, exifIfd == null && gpsIfd == null && hasThumb ? ifd1Off : 0);
            if (exifIfd != null) {
                writeIfd(tiffOut, exifOff, exifIfd, le, cursor, gpsIfd == null && hasThumb ? ifd1Off : 0);
            }
            if (gpsIfd != null) {
                writeIfd(tiffOut, gpsOff, gpsIfd, le, cursor, hasThumb ? ifd1Off : 0);
            }
            if (hasThumb) {
                // minimal IFD1: JPEGInterchangeFormat offset + length + compression=6
                List<Entry> i1 = new ArrayList<>();
                byte[] comp = new byte[2];
                put16(comp, 0, 6, le);
                i1.add(new Entry(0x0103, 3, 1, comp));
                int thumbStart = ifd1Off + 2 + 2 * 12 + 4;
                byte[] offB = new byte[4];
                put32(offB, 0, thumbStart, le);
                i1.add(new Entry(0x0201, 4, 1, offB));
                byte[] lenB = new byte[4];
                put32(lenB, 0, thumbnailJpeg.length, le);
                i1.add(new Entry(0x0202, 4, 1, lenB));
                int[] c2 = new int[]{thumbStart};
                writeIfd(tiffOut, ifd1Off, i1, le, c2, 0);
                System.arraycopy(thumbnailJpeg, 0, tiffOut, thumbStart, thumbnailJpeg.length);
            }
            return tiffOut;
        }

        private List<Entry> allEntries() {
            List<Entry> all = new ArrayList<>(ifd0);
            if (exifIfd != null) all.addAll(exifIfd);
            if (gpsIfd != null) all.addAll(gpsIfd);
            return all;
        }

        private static void patchPointer(List<Entry> list, int tag, int offset, boolean le) {
            for (int i = 0; i < list.size(); i++) {
                Entry e = list.get(i);
                if (e.tag == tag && e.type == 4 && e.count == 1) {
                    byte[] d = new byte[4];
                    put32(d, 0, offset, le);
                    list.set(i, new Entry(tag, 4, 1, d));
                }
            }
        }

        private static void writeIfd(byte[] out, int off, List<Entry> entries, boolean le,
                int[] cursor, int nextIfd) {
            if (entries.size() > 65535) entries = entries.subList(0, 65535);
            put16(out, off, entries.size(), le);
            int p = off + 2;
            for (Entry e : entries) {
                put16(out, p, e.tag, le);
                put16(out, p + 2, e.type, le);
                put32(out, p + 4, e.count, le);
                if (e.data.length <= 4) {
                    System.arraycopy(e.data, 0, out, p + 8, e.data.length);
                } else {
                    int at = cursor[0];
                    System.arraycopy(e.data, 0, out, at, e.data.length);
                    put32(out, p + 8, at, le);
                    cursor[0] = at + ((e.data.length + 1) & ~1);
                }
                p += 12;
            }
            put32(out, p, nextIfd, le);
        }

        private static int read16(byte[] d, int at, boolean le) {
            return le ? ((d[at] & 0xff) | ((d[at + 1] & 0xff) << 8))
                    : (((d[at] & 0xff) << 8) | (d[at + 1] & 0xff));
        }

        private static long read32(byte[] d, int at, boolean le) {
            long a = d[at] & 0xff, b = d[at + 1] & 0xff, c = d[at + 2] & 0xff, e = d[at + 3] & 0xff;
            return le ? (a | (b << 8) | (c << 16) | (e << 24)) : ((a << 24) | (b << 16) | (c << 8) | e);
        }

        private static void put16(byte[] d, int at, int v, boolean le) {
            if (le) {
                d[at] = (byte) v; d[at + 1] = (byte) (v >> 8);
            } else {
                d[at] = (byte) (v >> 8); d[at + 1] = (byte) v;
            }
        }

        private static void put32(byte[] d, int at, long v, boolean le) {
            if (le) {
                d[at] = (byte) v; d[at + 1] = (byte) (v >> 8); d[at + 2] = (byte) (v >> 16);
                d[at + 3] = (byte) (v >> 24);
            } else {
                d[at] = (byte) (v >> 24); d[at + 1] = (byte) (v >> 16); d[at + 2] = (byte) (v >> 8);
                d[at + 3] = (byte) v;
            }
        }
    }
}
