package com.tongluosao.gallerysync.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Builds an mgs-meta/2 sidecar from the local original bytes (spec 4.7 / 7.1).
 * Pure Java so it can be exercised on the JVM.
 */
public final class MetaSidecarBuilder {

    private MetaSidecarBuilder() {
    }

    /** Taken fields derived per §4.7 (source priority EXIF -> MP4 -> filename -> gallery). */
    static final class TakenInfo {
        long takenMs;
        String takenSource;
        String takenLocal;
        Integer tzOffsetMinutes;
    }

    /** Result of §4.7.6 wallToEpoch: absolute instant plus the device offset used. */
    static final class WallResult {
        final long takenMs;
        final int tzMinutes;

        WallResult(long takenMs, int tzMinutes) {
            this.takenMs = takenMs;
            this.tzMinutes = tzMinutes;
        }
    }

    /**
     * Build a v2 sidecar for the local original file.
     *
     * @param file        local original bytes (already verified against sha/length by the caller)
     * @param sha256      lowercase sha256 of the bytes
     * @param length      byte length
     * @param localMtime  local file last-modified (ms) or 0 when unknown
     * @param gallery     optional album row evidence (may be null)
     * @param backend     "java" or "native"
     * @param version     generator version (<= 64 bytes)
     * @param writtenAtMs wall clock when the sidecar is written
     */
    public static MetaV2 buildForUpload(File file, String sha256, long length, long localMtime,
            MetaV2.Gallery gallery, String backend, String version, long writtenAtMs) {
        return buildForUpload(file, sha256, length, localMtime, gallery, backend, version,
                writtenAtMs, TimeZone.getDefault());
    }

    /**
     * Same as above with an explicit device timezone D (§4.7.1). Tests inject D here
     * instead of relying on the machine default; production passes TimeZone.getDefault().
     */
    public static MetaV2 buildForUpload(File file, String sha256, long length, long localMtime,
            MetaV2.Gallery gallery, String backend, String version, long writtenAtMs,
            TimeZone deviceZone) {
        if (file == null || !file.isFile() || sha256 == null || !MetaV2.isSha256(sha256)
                || length < 0L || file.length() != length) {
            return null;
        }
        String name = file.getName();
        String kind = MetaV2.kindOfFileName(name);
        if (kind == null) {
            return null;
        }
        MetaV2 meta = new MetaV2();
        meta.schema = MetaV2.SCHEMA;
        meta.length = length;
        meta.sha256 = sha256.toLowerCase(Locale.US);
        meta.kind = kind;
        meta.generatorBackend = ("native".equals(backend)) ? "native" : "java";
        meta.generatorVersion = version == null ? "" : (version.length() > 64 ? version.substring(0, 64) : version);
        meta.writtenAtMs = writtenAtMs > 0L ? writtenAtMs : System.currentTimeMillis();
        meta.media = new MetaV2.Media();
        meta.media.format = MetaV2.formatOfFileName(name);
        meta.media.video = "video".equals(kind);
        TimeZone zone = deviceZone == null ? TimeZone.getDefault() : deviceZone;
        // mtime: only when plausible and not in the future (spec 4.7).
        if (localMtime > 0L && CaptureTimePriority.plausible(localMtime)
                && localMtime <= meta.writtenAtMs + 86400_000L) {
            meta.mtimeMs = localMtime;
            meta.mtimeSource = "fs";
        }
        if ("image".equals(kind)) {
            fillImage(meta, file, name);
        } else {
            fillVideo(meta, file, name);
        }
        MetaV2.Exif exif = meta.embedded != null ? meta.embedded.exif : null;
        MetaV2.Mp4 mp4 = meta.embedded != null ? meta.embedded.mp4 : null;
        TakenInfo taken = deriveTaken(exif, mp4, name, gallery, zone);
        if (taken != null && CaptureTimePriority.plausible(taken.takenMs) && taken.takenSource != null) {
            meta.takenMs = taken.takenMs;
            meta.takenSource = taken.takenSource;
            meta.takenLocal = taken.takenLocal;
            if (taken.tzOffsetMinutes != null && taken.tzOffsetMinutes >= -840
                    && taken.tzOffsetMinutes <= 840) {
                meta.tzOffsetMinutes = taken.tzOffsetMinutes;
            }
        }
        if (gallery != null && !gallery.isEmpty()) {
            meta.gallery = gallery;
        }
        return meta;
    }

    /**
     * Derive taken fields from the first valid source in the §4.7 priority order
     * EXIF -> MP4 -> filename -> gallery. Returns null when no source is valid.
     * Device timezone D is only used to interpret wall clocks (EXIF without a paired
     * Offset, filename wall stamps) and to render takenLocal; it never supplies "now".
     */
    static TakenInfo deriveTaken(MetaV2.Exif exif, MetaV2.Mp4 mp4, String fileName,
            MetaV2.Gallery gallery, TimeZone deviceZone) {
        TimeZone zone = deviceZone == null ? TimeZone.getDefault() : deviceZone;
        // 1. EXIF: date tag order Original -> Digitized -> DateTime. The OffsetTime*
        // tag must be paired with the selected date tag (no cross-group borrowing).
        if (exif != null && exif.strings != null) {
            String[][] pairs = {
                    {"dateTimeOriginal", "offsetTimeOriginal"},
                    {"dateTimeDigitized", "offsetTimeDigitized"},
                    {"dateTime", "offsetTime"},
            };
            for (String[] pair : pairs) {
                String rawDate = exif.strings.get(pair[0]);
                if (rawDate == null) continue;
                String wall = parseWallClock(rawDate);
                if (wall == null) continue;  // try the next date tag
                String offText = exif.strings.get(pair[1]);
                if (offText != null && !offText.isEmpty()) {
                    int tz = parseOffsetMinutes(offText);
                    if (tz == Integer.MIN_VALUE) break;  // fail-closed -> MP4 (no device fallback)
                    long wallMs = wallClockUtcMs(wall);
                    if (wallMs == Long.MIN_VALUE) break;
                    long t = wallMs - tz * 60_000L;
                    if (CaptureTimePriority.plausible(t)) {
                        TakenInfo info = new TakenInfo();
                        info.takenMs = t;
                        info.takenSource = "exif";
                        info.takenLocal = wall;
                        info.tzOffsetMinutes = tz;
                        return info;
                    }
                    break;  // selected date tag decided; invalid -> MP4
                }
                // No paired Offset: interpret the wall clock in device timezone D
                // and record D's offset at that instant in tzOffsetMinutes.
                WallResult r = wallToEpoch(wall, zone);
                if (r != null && CaptureTimePriority.plausible(r.takenMs)) {
                    TakenInfo info = new TakenInfo();
                    info.takenMs = r.takenMs;
                    info.takenSource = "exif";
                    info.takenLocal = wall;
                    info.tzOffsetMinutes = r.tzMinutes;
                    return info;
                }
                break;
            }
        }
        // 2. MP4 mvhd.creation_time (UTC): tzOffsetMinutes=0 explicit, takenLocal in UTC.
        if (mp4 != null && mp4.creationTime != null && !mp4.creationTime.isEmpty()) {
            long t = parseIsoUtc(mp4.creationTime);
            if (t > 0L && CaptureTimePriority.plausible(t)) {
                TakenInfo info = new TakenInfo();
                info.takenMs = t;
                info.takenSource = "mp4";
                info.takenLocal = renderUtc(t);
                info.tzOffsetMinutes = 0;
                return info;
            }
        }
        // 3. Filename: wall-clock stamps are interpreted in D (DST aware) and rendered
        // in D; 13-digit epoch-ms names are absolute. tzOffsetMinutes is never written.
        if (fileName != null) {
            FilenameTimeParser.Fields f = FilenameTimeParser.parseFields(fileName);
            if (f != null) {
                if (f.epochMs) {
                    if (CaptureTimePriority.plausible(f.ms)) {
                        TakenInfo info = new TakenInfo();
                        info.takenMs = f.ms;
                        info.takenSource = "filename";
                        info.takenLocal = renderLocal(f.ms, zone);
                        return info;
                    }
                } else {
                    String wall = formatWall(f.year, f.month, f.day, f.hour, f.minute, f.second);
                    WallResult r = wallToEpoch(wall, zone);
                    if (r != null && CaptureTimePriority.plausible(r.takenMs)) {
                        TakenInfo info = new TakenInfo();
                        info.takenMs = r.takenMs;
                        info.takenSource = "filename";
                        info.takenLocal = renderLocal(r.takenMs, zone);
                        return info;
                    }
                }
            }
        }
        // 4. Gallery dateTakenMs (fallback mixedDateTimeMs): absolute epoch ms as-is,
        // rendered in D, tzOffsetMinutes never written.
        if (gallery != null) {
            long[] candidates = {
                    gallery.dateTakenMs == null ? 0L : gallery.dateTakenMs,
                    gallery.mixedDateTimeMs == null ? 0L : gallery.mixedDateTimeMs,
            };
            for (long g : candidates) {
                if (CaptureTimePriority.plausible(g)) {
                    TakenInfo info = new TakenInfo();
                    info.takenMs = g;
                    info.takenSource = "gallery";
                    info.takenLocal = renderLocal(g, zone);
                    return info;
                }
            }
        }
        return null;
    }

    /** "YYYY-MM-DD HH:MM:SS" for already validated wall-clock fields. */
    static String formatWall(int year, int month, int day, int hour, int minute, int second) {
        return String.format(Locale.US, "%04d-%02d-%02d %02d:%02d:%02d",
                year, month, day, hour, minute, second);
    }

    /**
     * Parse EXIF "YYYY:MM:DD HH:MM:SS" or "YYYY-MM-DD HH:MM:SS" (trailing NUL/space
     * trimmed) into a validated dash-form wall clock; null when malformed (§4.7.6).
     */
    static String parseWallClock(String raw) {
        if (raw == null) return null;
        int n = raw.length();
        while (n > 0 && (raw.charAt(n - 1) == '\0' || raw.charAt(n - 1) == ' ')) n--;
        if (n != 19) return null;
        String s = raw.substring(0, n);
        boolean colonDate = s.charAt(4) == ':' && s.charAt(7) == ':';
        boolean dashDate = s.charAt(4) == '-' && s.charAt(7) == '-';
        if (!colonDate && !dashDate) return null;
        if (s.charAt(10) != ' ' || s.charAt(13) != ':' || s.charAt(16) != ':') return null;
        for (int i = 0; i < 19; i++) {
            if (i == 4 || i == 7 || i == 10 || i == 13 || i == 16) continue;
            char c = s.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        int y = Integer.parseInt(s.substring(0, 4));
        int mo = Integer.parseInt(s.substring(5, 7));
        int d = Integer.parseInt(s.substring(8, 10));
        int h = Integer.parseInt(s.substring(11, 13));
        int mi = Integer.parseInt(s.substring(14, 16));
        int sec = Integer.parseInt(s.substring(17, 19));
        if (y < 1970 || y > 2200) return null;
        if (mo < 1 || mo > 12 || h > 23 || mi > 59 || sec > 59) return null;
        int[] days = {31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};
        boolean leap = (y % 4 == 0 && y % 100 != 0) || (y % 400 == 0);
        int maxDay = (mo == 2 && leap) ? 29 : days[mo - 1];
        if (d < 1 || d > maxDay) return null;
        return s.substring(0, 4) + "-" + s.substring(5, 7) + "-" + s.substring(8, 10) + s.substring(10);
    }

    /** Wall clock (validated dash form) interpreted as UTC milliseconds; Long.MIN_VALUE when malformed. */
    static long wallClockUtcMs(String dash) {
        if (dash == null || dash.length() != 19) return Long.MIN_VALUE;
        try {
            GregorianCalendar cal = new GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.US);
            cal.setLenient(false);
            cal.clear();
            cal.set(Integer.parseInt(dash.substring(0, 4)), Integer.parseInt(dash.substring(5, 7)) - 1,
                    Integer.parseInt(dash.substring(8, 10)), Integer.parseInt(dash.substring(11, 13)),
                    Integer.parseInt(dash.substring(14, 16)), Integer.parseInt(dash.substring(17, 19)));
            return cal.getTimeInMillis();
        } catch (RuntimeException e) {
            return Long.MIN_VALUE;
        }
    }

    /** D's offset minutes at the instant epochMs; Integer.MIN_VALUE when outside [-840,840]. */
    static int offsetAt(long epochMs, TimeZone zone) {
        TimeZone z = zone == null ? TimeZone.getDefault() : zone;
        int minutes = z.getOffset(epochMs) / 60_000;
        return (minutes >= -840 && minutes <= 840) ? minutes : Integer.MIN_VALUE;
    }

    /** Render epochMs as "YYYY-MM-DD HH:MM:SS" in the given zone. */
    static String renderLocal(long epochMs, TimeZone zone) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        fmt.setTimeZone(zone == null ? TimeZone.getDefault() : zone);
        return fmt.format(new Date(epochMs));
    }

    /** Render epochMs as "YYYY-MM-DD HH:MM:SS" in UTC. */
    static String renderUtc(long epochMs) {
        return renderLocal(epochMs, TimeZone.getTimeZone("UTC"));
    }

    /**
     * §4.7.6 wallToEpoch: interpret a wall clock in device timezone D with DST rules.
     * Candidate offsets are the distinct D offsets within +/-48h of the wall clock
     * interpreted as UTC; a candidate is valid only when D renders that instant back to
     * the same wall clock. One candidate wins; an overlap (two) takes the earlier UTC
     * instant; a gap (zero) or more than two candidates is invalid (fail-closed).
     */
    static WallResult wallToEpoch(String wall, TimeZone zone) {
        String norm = parseWallClock(wall);
        if (norm == null) return null;
        long wm = wallClockUtcMs(norm);
        if (wm == Long.MIN_VALUE) return null;
        TimeZone z = zone == null ? TimeZone.getDefault() : zone;
        LinkedHashSet<Integer> offsets = new LinkedHashSet<>();
        for (int k = -48; k <= 48; k++) {
            int o = offsetAt(wm + k * 3_600_000L, z);
            if (o != Integer.MIN_VALUE) offsets.add(o);
        }
        int atWm = offsetAt(wm, z);
        if (atWm != Integer.MIN_VALUE) offsets.add(atWm);
        int valid = 0;
        long bestT = 0L;
        int bestO = 0;
        for (int o : offsets) {
            long t = wm - o * 60_000L;
            int atT = offsetAt(t, z);
            if (atT != o) continue;
            if (!renderLocal(t, z).equals(norm)) continue;
            valid++;
            if (valid == 1 || t < bestT) {
                bestT = t;
                bestO = o;
            }
            if (valid > 2) break;
        }
        if (valid < 1 || valid > 2) return null;
        return new WallResult(bestT, bestO);
    }

    /** Parse EXIF OffsetTime strictly: exactly "±HH:MM" (HH 00..14, MM 00..59, HH=14 -> MM=00). */
    static int parseOffsetMinutes(String value) {
        if (value == null || value.length() != 6) return Integer.MIN_VALUE;
        char sign = value.charAt(0);
        if (sign != '+' && sign != '-') return Integer.MIN_VALUE;
        if (value.charAt(3) != ':') return Integer.MIN_VALUE;
        for (int i = 1; i < 6; i++) {
            if (i == 3) continue;
            char c = value.charAt(i);
            if (c < '0' || c > '9') return Integer.MIN_VALUE;
        }
        int hh = (value.charAt(1) - '0') * 10 + (value.charAt(2) - '0');
        int mm = (value.charAt(4) - '0') * 10 + (value.charAt(5) - '0');
        if (hh > 14 || mm > 59) return Integer.MIN_VALUE;
        if (hh == 14 && mm != 0) return Integer.MIN_VALUE;
        int v = hh * 60 + mm;
        return sign == '-' ? -v : v;
    }

    /** Parse "YYYY-MM-DDTHH:MM:SSZ" into UTC epoch ms; 0 when malformed/not plausible. */
    static long parseIsoUtc(String value) {
        if (value == null || value.length() != 20) return 0L;
        if (value.charAt(4) != '-' || value.charAt(7) != '-' || value.charAt(10) != 'T'
                || value.charAt(13) != ':' || value.charAt(16) != ':' || value.charAt(19) != 'Z') {
            return 0L;
        }
        for (int i = 0; i < 19; i++) {
            if (i == 4 || i == 7 || i == 10 || i == 13 || i == 16) continue;
            char c = value.charAt(i);
            if (c < '0' || c > '9') return 0L;
        }
        try {
            int y = Integer.parseInt(value.substring(0, 4));
            int mo = Integer.parseInt(value.substring(5, 7));
            int d = Integer.parseInt(value.substring(8, 10));
            int h = Integer.parseInt(value.substring(11, 13));
            int mi = Integer.parseInt(value.substring(14, 16));
            int sec = Integer.parseInt(value.substring(17, 19));
            if (mo < 1 || mo > 12 || d < 1 || d > 31 || h > 23 || mi > 59 || sec > 60) return 0L;
            GregorianCalendar cal = new GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.US);
            cal.clear();
            cal.set(y, mo - 1, d, h, mi, sec);
            long ms = cal.getTimeInMillis();
            return CaptureTimePriority.plausible(ms) ? ms : 0L;
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    /** Formats whose embedded block this build can actually parse (J7 completeness rule). */
    /**
     * Field-level completeness (F14, mirrors C++ sidecar_complete): does the existing sidecar
     * embedded block cover everything the local probe found? A richer existing sidecar is not
     * required to be a subset in the other direction: extra old fields are preserved separately.
     */
    static boolean embeddedComplete(MetaV2.Embedded sidecar, MetaV2.Embedded local) {
        if (local == null || local.isEmpty()) return true;
        if (sidecar == null) return false;
        if (local.mp4 != null && sidecar.mp4 == null) return false;
        if (exifPresent(local.exif) && !exifPresent(sidecar.exif)) return false;
        if (Boolean.TRUE.equals(local.xmpPresent) && !Boolean.TRUE.equals(sidecar.xmpPresent)) {
            return false;
        }
        if (local.xmpSha256 != null && (sidecar.xmpSha256 == null
                || !local.xmpSha256.equalsIgnoreCase(sidecar.xmpSha256))) {
            return false;
        }
        if (Boolean.TRUE.equals(local.iccPresent) && !Boolean.TRUE.equals(sidecar.iccPresent)) {
            return false;
        }
        if (local.iccSha256 != null && (sidecar.iccSha256 == null
                || !local.iccSha256.equalsIgnoreCase(sidecar.iccSha256))) {
            return false;
        }
        if (local.iccProfile != null && !local.iccProfile.equals(sidecar.iccProfile)) {
            return false;
        }
        return true;
    }

    /**
     * C++ sidecar_complete equivalent (sidecar_v2.cpp:2299-2319, F20): schema v2 with a valid
     * length/sha256/kind binding and every embedded field the local probe found covered.
     * generator/writtenAtMs/mtime/taken/gallery are intentionally not part of completeness.
     */
    static boolean sidecarComplete(MetaV2 sidecar, MetaV2.Embedded local) {
        if (sidecar == null || !MetaV2.SCHEMA.equals(sidecar.schema)) return false;
        if (sidecar.length < 0L || !MetaV2.isSha256(sidecar.sha256)) return false;
        if (!"image".equals(sidecar.kind) && !"video".equals(sidecar.kind)) return false;
        return embeddedComplete(sidecar.embedded, local);
    }

    private static boolean exifPresent(MetaV2.Exif exif) {
        return exif != null && (!exif.strings.isEmpty() || !exif.ints.isEmpty()
                || !exif.numbers.isEmpty() || !exif.gpsStrings.isEmpty()
                || !exif.gpsNumbers.isEmpty());
    }

    /** Merge an older sidecar embedded block into the freshly generated one, never dropping fields. */
    static void mergeEmbedded(MetaV2.Embedded gen, MetaV2.Embedded old) {
        if (gen == null || old == null) return;
        if (old.exif != null) {
            if (gen.exif == null) {
                gen.exif = old.exif;
            } else {
                for (java.util.Map.Entry<String, String> e : old.exif.strings.entrySet()) {
                    if (!gen.exif.strings.containsKey(e.getKey())) {
                        gen.exif.strings.put(e.getKey(), e.getValue());
                    }
                }
                for (java.util.Map.Entry<String, Integer> e : old.exif.ints.entrySet()) {
                    if (!gen.exif.ints.containsKey(e.getKey())) {
                        gen.exif.ints.put(e.getKey(), e.getValue());
                    }
                }
                for (java.util.Map.Entry<String, Double> e : old.exif.numbers.entrySet()) {
                    if (!gen.exif.numbers.containsKey(e.getKey())) {
                        gen.exif.numbers.put(e.getKey(), e.getValue());
                    }
                }
                for (java.util.Map.Entry<String, String> e : old.exif.gpsStrings.entrySet()) {
                    if (!gen.exif.gpsStrings.containsKey(e.getKey())) {
                        gen.exif.gpsStrings.put(e.getKey(), e.getValue());
                    }
                }
                for (java.util.Map.Entry<String, Double> e : old.exif.gpsNumbers.entrySet()) {
                    if (!gen.exif.gpsNumbers.containsKey(e.getKey())) {
                        gen.exif.gpsNumbers.put(e.getKey(), e.getValue());
                    }
                }
            }
        }
        if (gen.xmpPresent == null && old.xmpPresent != null) gen.xmpPresent = old.xmpPresent;
        if (gen.xmpSha256 == null && old.xmpSha256 != null) gen.xmpSha256 = old.xmpSha256;
        if (gen.iccPresent == null && old.iccPresent != null) gen.iccPresent = old.iccPresent;
        if (gen.iccSha256 == null && old.iccSha256 != null) gen.iccSha256 = old.iccSha256;
        if (gen.iccProfile == null && old.iccProfile != null) gen.iccProfile = old.iccProfile;
        if (gen.mp4 == null && old.mp4 != null) gen.mp4 = old.mp4;
    }

    static boolean isEmbeddedReadable(String format) {
        if (format == null) return false;
        switch (format) {
            case "jpeg": case "png": case "webp": case "gif": case "bmp":
            case "heic": case "heif": case "dng":
            case "mp4": case "quicktime": case "3gp":
                return true;
            default:
                return false;
        }
    }

    private static void fillImage(MetaV2 meta, File file, String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        byte[] head = readHead(file, 1024 * 1024);
        if (head == null) {
            // Unreadable header: keep media.format/video, only dimensions stay absent.
            meta.media.width = null;
            meta.media.height = null;
            return;
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            JpegExif.Header holder = JpegExif.read(head);
            if (holder != null) {
                if (holder.width > 0 && holder.height > 0) {
                    meta.media.width = holder.width;
                    meta.media.height = holder.height;
                }
                if (holder.orientation >= 1 && holder.orientation <= 8) {
                    meta.media.orientation = holder.orientation;
                    if (holder.orientation == 3) meta.media.rot = 180;
                    else if (holder.orientation == 6) meta.media.rot = 90;
                    else if (holder.orientation == 8) meta.media.rot = 270;
                }
                if (holder.tags != null && !isExifEmpty(holder.tags)) {
                    ensureEmbedded(meta).exif = holder.tags;
                }
            }
            fillJpegXmpIcc(meta, head);
        } else if (lower.endsWith(".png")) {
            int[] dims = PngDims.read(head);
            if (dims != null) {
                meta.media.width = dims[0];
                meta.media.height = dims[1];
            }
            fillPngEmbedded(meta, head);
        } else if (lower.endsWith(".heic") || lower.endsWith(".heif")) {
            MetaV2.Exif exif = HeifExif.read(readHead(file, 8 * 1024 * 1024));
            if (exif != null && !isExifEmpty(exif)) {
                ensureEmbedded(meta).exif = exif;
            }
        } else if (lower.endsWith(".dng")) {
            MetaV2.Exif exif = JpegExif.readTiffTags(readHead(file, 8 * 1024 * 1024));
            if (exif != null && !isExifEmpty(exif)) {
                ensureEmbedded(meta).exif = exif;
            }
        } else if (lower.endsWith(".bmp")) {
            int[] dims = bmpDims(head);
            if (dims != null) {
                meta.media.width = dims[0];
                meta.media.height = dims[1];
            }
        } else if (lower.endsWith(".webp") || lower.endsWith(".gif")) {
            int[] dims = WebpGifDims.read(head);
            if (dims != null) {
                meta.media.width = dims[0];
                meta.media.height = dims[1];
            }
        }
        if (meta.media.width == null || meta.media.height == null
                || meta.media.width <= 0 || meta.media.height <= 0) {
            // Dimensions are optional (schema allows absent) but width/height must both be valid.
            meta.media.width = null;
            meta.media.height = null;
        }
    }

    private static MetaV2.Embedded ensureEmbedded(MetaV2 meta) {
        if (meta.embedded == null) meta.embedded = new MetaV2.Embedded();
        return meta.embedded;
    }

    private static int[] bmpDims(byte[] d) {
        if (d == null || d.length < 26 || d[0] != 'B' || d[1] != 'M') return null;
        int w = (int) le32(d, 18);
        int h = (int) le32(d, 22);
        if (h < 0) h = -h;
        if (w <= 0 || h <= 0 || w > 1_000_000 || h > 1_000_000) return null;
        return new int[]{w, h};
    }

    private static long le32(byte[] d, int p) {
        return (d[p] & 0xffL) | ((d[p + 1] & 0xffL) << 8) | ((d[p + 2] & 0xffL) << 16)
                | ((d[p + 3] & 0xffL) << 24);
    }

    private static long be32(byte[] d, int p) {
        return ((d[p] & 0xffL) << 24) | ((d[p + 1] & 0xffL) << 16)
                | ((d[p + 2] & 0xffL) << 8) | (d[p + 3] & 0xffL);
    }

    private static String sha256Hex(byte[] data, int off, int len) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            md.update(data, off, len);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : md.digest()) sb.append(String.format(Locale.US, "%02x", b & 0xff));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            return null;
        }
    }

    /** JPEG APP1 XMP (full package incl. xpacket PI) and APP2 ICC profile digests (spec §4.4). */
    private static void fillJpegXmpIcc(MetaV2 meta, byte[] d) {
        int pos = 2;
        int segs = 0;
        byte[][] iccChunks = new byte[256][];
        int iccTotal = 0;
        int iccCount = -1;
        int iccSeen = 0;
        while (pos + 4 <= d.length && segs++ < 4096) {
            if ((d[pos] & 0xff) != 0xFF) break;
            int marker = d[pos + 1] & 0xff;
            if (marker == 0xFF) { pos++; continue; }
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                pos += 2;
                continue;
            }
            if (marker == 0xDA || marker == 0xD9) break;
            int length = ((d[pos + 2] & 0xff) << 8) | (d[pos + 3] & 0xff);
            if (length < 2 || pos + 2 + length > d.length) break;
            int segStart = pos + 2;
            int segEnd = segStart + length;
            int dataAt = segStart + 2;
            if (marker == 0xE1 && length >= 31 && startsWithAscii(d, dataAt,
                    "http://ns.adobe.com/xap/1.0/") && d[dataAt + 28] == 0) {
                int xmpAt = dataAt + 29;
                int xmpLen = segEnd - xmpAt;
                if (xmpLen > 0) {
                    ensureEmbedded(meta).xmpPresent = true;
                    ensureEmbedded(meta).xmpSha256 = sha256Hex(d, xmpAt, xmpLen);
                }
            } else if (marker == 0xE2 && length >= 16 && startsWithAscii(d, dataAt,
                    "ICC_PROFILE") && d[dataAt + 11] == 0) {
                int seq = d[dataAt + 12] & 0xff;
                int count = d[dataAt + 13] & 0xff;
                int chunkAt = dataAt + 14;
                int chunkLen = segEnd - chunkAt;
                if (count > 0 && seq >= 1 && seq <= count && chunkLen > 0) {
                    iccChunks[seq] = java.util.Arrays.copyOfRange(d, chunkAt, segEnd);
                    iccTotal += chunkLen;
                    if (iccCount < 0) iccCount = count;
                    iccSeen++;
                }
            }
            pos = segEnd;
        }
        if (iccCount > 0 && iccSeen >= iccCount && iccTotal > 0) {
            byte[] profile = new byte[iccTotal];
            int at = 0;
            boolean complete = true;
            for (int i = 1; i <= iccCount; i++) {
                if (iccChunks[i] == null) { complete = false; break; }
                System.arraycopy(iccChunks[i], 0, profile, at, iccChunks[i].length);
                at += iccChunks[i].length;
            }
            if (complete) {
                MetaV2.Embedded emb = ensureEmbedded(meta);
                emb.iccPresent = true;
                emb.iccSha256 = sha256Hex(profile, 0, profile.length);
                String desc = IccProfile.description(profile);
                if (desc != null) emb.iccProfile = desc;
            }
        }
    }

    /** PNG eXIf TIFF tags + XMP (iTXt uncompressed) + iCCP presence (spec §4.4). */
    private static void fillPngEmbedded(MetaV2 meta, byte[] d) {
        if (d == null || d.length < 8 || (d[0] & 0xff) != 0x89 || d[1] != 'P') return;
        int pos = 8;
        int chunks = 0;
        while (pos + 12 <= d.length && chunks++ < 4096) {
            long len = be32(d, pos);
            if (len < 0 || len > 16 * 1024 * 1024 || pos + 12 + len > d.length) break;
            String type = new String(d, pos + 4, 4, StandardCharsets.US_ASCII);
            int dataAt = pos + 8;
            int dataEnd = dataAt + (int) len;
            if ("eXIf".equals(type)) {
                byte[] tiff = java.util.Arrays.copyOfRange(d, dataAt, dataEnd);
                MetaV2.Exif exif = JpegExif.readTiffTags(tiff);
                if (exif != null && !isExifEmpty(exif)) ensureEmbedded(meta).exif = exif;
            } else if ("iCCP".equals(type)) {
                ensureEmbedded(meta).iccPresent = true;
            } else if ("iTXt".equals(type)) {
                int keyEnd = dataAt;
                while (keyEnd < dataEnd && d[keyEnd] != 0) keyEnd++;
                String keyword = new String(d, dataAt, keyEnd - dataAt, StandardCharsets.US_ASCII);
                if ("XML:com.adobe.xmp".equals(keyword) && keyEnd + 3 <= dataEnd) {
                    int compFlag = d[keyEnd + 1] & 0xff;
                    if (compFlag == 0) {
                        int textAt = keyEnd + 3;
                        while (textAt < dataEnd && d[textAt] != 0) textAt++; // language tag
                        textAt++;
                        while (textAt < dataEnd && d[textAt] != 0) textAt++; // translated keyword
                        textAt++;
                        if (textAt < dataEnd) {
                            ensureEmbedded(meta).xmpPresent = true;
                            ensureEmbedded(meta).xmpSha256 = sha256Hex(d, textAt, dataEnd - textAt);
                        }
                    }
                }
            }
            pos = dataEnd + 4;
        }
    }

    private static boolean startsWithAscii(byte[] d, int at, String prefix) {
        if (at < 0 || at + prefix.length() > d.length) return false;
        for (int i = 0; i < prefix.length(); i++) {
            if ((d[at + i] & 0xff) != (prefix.charAt(i) & 0xff)) return false;
        }
        return true;
    }

    private static void fillVideo(MetaV2 meta, File file, String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (!(lower.endsWith(".mp4") || lower.endsWith(".m4v") || lower.endsWith(".mov")
                || lower.endsWith(".3gp") || lower.endsWith(".3gpp"))) {
            meta.media = new MetaV2.Media();
            meta.media.video = true;
            meta.media.format = MetaV2.formatOfFileName(name);
            return;
        }
        Mp4Info.Info info = Mp4Info.read(file);
        if (info == null) {
            return;
        }
        if (info.width != null && info.height != null && info.width > 0 && info.height > 0
                && info.width <= 1_000_000 && info.height <= 1_000_000) {
            meta.media.width = (int) (long) info.width;
            meta.media.height = (int) (long) info.height;
        }
        if (info.durationMs != null && info.durationMs >= 0L) {
            meta.media.durationMs = info.durationMs;
        }
        if (info.rotation != null && (info.rotation == 90 || info.rotation == 180
                || info.rotation == 270 || info.rotation == 0)) {
            meta.media.rot = info.rotation;
        }
        if (info.creationTime != null || (info.timescale != null && info.timescale > 0L)
                || (info.durationMs != null && info.durationMs > 0L)
                || info.title != null || info.artist != null || info.comment != null
                || info.album != null || info.date != null || info.encoder != null
                || info.location != null || info.language != null) {
            MetaV2.Mp4 mp4 = new MetaV2.Mp4();
            mp4.creationTime = info.creationTime;
            mp4.modificationTime = info.modificationTime;
            if (info.timescale != null && info.timescale > 0L) mp4.timescale = info.timescale;
            if (info.durationMs != null && info.durationMs >= 0L) mp4.durationMs = info.durationMs;
            mp4.title = info.title;
            mp4.artist = info.artist;
            mp4.comment = info.comment;
            mp4.album = info.album;
            mp4.date = info.date;
            mp4.encoder = info.encoder;
            mp4.location = info.location;
            mp4.language = info.language;
            if (info.videoWidth != null && info.videoWidth > 0) mp4.videoWidth = info.videoWidth;
            if (info.videoHeight != null && info.videoHeight > 0) mp4.videoHeight = info.videoHeight;
            if (info.rotation != null && (info.rotation == 0 || info.rotation == 90
                    || info.rotation == 180 || info.rotation == 270)) {
                mp4.rot = info.rotation;
            }
            meta.embedded = new MetaV2.Embedded();
            meta.embedded.mp4 = mp4;
        }
    }

    private static boolean isExifEmpty(MetaV2.Exif exif) {
        return exif.strings.isEmpty() && exif.ints.isEmpty() && exif.numbers.isEmpty()
                && exif.gpsStrings.isEmpty() && exif.gpsNumbers.isEmpty();
    }

    private static byte[] readHead(File file, int max) {
        try (InputStream in = new FileInputStream(file)) {
            return MetaV2.readAll(in, max);
        } catch (IOException e) {
            return null;
        }
    }

}
