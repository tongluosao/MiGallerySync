package com.tongluosao.gallerysync.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * mgs-meta/2 remote sidecar: complete file metadata (except creation time) bound to the
 * original upload bytes by length + sha256. See src/test/resources/meta-vectors/.
 *
 * <p>Pure Java (no Android classes) so every rule is testable on the JVM and the HTTP
 * layer (MetaSidecar) stays a thin adapter.
 */
public final class MetaV2 {

    public static final String SCHEMA = "mgs-meta/2";
    public static final String SCHEMA_V1 = "mgs-meta/1";
    public static final int MAX_BYTES = 32768;
    public static final int EMBEDDED_MAX_BYTES = 16 * 1024;
    public static final int MAX_STRING_BYTES = 512;
    public static final int MAX_LONG_STRING_BYTES = 1024;

    /** Parse verdicts (section 13). */
    public enum Status {
        OK,
        MISSING,
        INVALID_SIZE,
        INVALID_JSON,
        UNKNOWN_SCHEMA,
        INVALID_FIELD
    }

    public static final class Envelope {
        public final Status status;
        public final String reason;
        public final MetaV2 meta;

        Envelope(Status status, String reason, MetaV2 meta) {
            this.status = status;
            this.reason = reason;
            this.meta = meta;
        }

        public boolean ok() {
            return status == Status.OK && meta != null;
        }
    }

    /** EXIF whitelist (section 4.4). Missing fields = unknown. */
    public static final class Exif {
        public final Map<String, String> strings = new LinkedHashMap<>();
        public final Map<String, Integer> ints = new LinkedHashMap<>();
        public final Map<String, Double> numbers = new LinkedHashMap<>();
        /** GPS whitelist: string / number channels kept in insertion order. */
        public final Map<String, String> gpsStrings = new LinkedHashMap<>();
        public final Map<String, Double> gpsNumbers = new LinkedHashMap<>();
    }

    public static final class Mp4 {
        public String creationTime;
        public String modificationTime;
        public Long timescale;
        public Long durationMs;
        public String title;
        public String artist;
        public String comment;
        public String album;
        public String date;
        public String encoder;
        public String location;
        public String language;
        public Integer videoWidth;
        public Integer videoHeight;
        public Integer rot;
    }

    public static final class Embedded {
        public Exif exif;
        public Boolean xmpPresent;
        public String xmpSha256;
        public Boolean iccPresent;
        public String iccSha256;
        public String iccProfile;
        public Mp4 mp4;

        public boolean isEmpty() {
            return exif == null && xmpPresent == null && xmpSha256 == null && iccPresent == null
                    && iccSha256 == null && iccProfile == null && mp4 == null;
        }
    }

    public static final class Media {
        public Integer width;
        public Integer height;
        public Long durationMs;
        public Integer rot;
        public Integer orientation;
        public String format;
        public Boolean video;
    }

    public static final class Gallery {
        public Long mediaId;
        public String serverId;
        public Long albumId;
        public String albumName;
        public String description;
        public Boolean isFavorite;
        public Long dateTakenMs;
        public Long mixedDateTimeMs;
        public Integer width;
        public Integer height;
        public Integer localFlag;

        public boolean isEmpty() {
            return mediaId == null && serverId == null && albumId == null && albumName == null
                    && description == null && isFavorite == null && dateTakenMs == null
                    && mixedDateTimeMs == null && width == null && height == null
                    && localFlag == null;
        }
    }

    public String schema = SCHEMA;
    public long length;
    public String sha256;
    public String kind;
    public long mtimeMs;            // 0 = absent
    public String mtimeSource;
    public long takenMs;            // 0 = absent
    public String takenSource;
    public String takenLocal;
    public Integer tzOffsetMinutes;
    public Media media;
    public Embedded embedded;
    public Gallery gallery;
    public String generatorBackend = "java";
    public String generatorVersion = "";
    public long writtenAtMs;
    public String previousSchema;

    public MetaV2() {
    }

    public boolean isVideo() {
        return "video".equals(kind);
    }

    public boolean hasMtime() {
        return mtimeMs > 0L && CaptureTimePriority.plausible(mtimeMs);
    }

    public boolean hasTaken() {
        return takenMs > 0L && CaptureTimePriority.plausible(takenMs);
    }

    /** A copy without embedded/gallery/media (used as a v1 baseline). */
    public MetaV2 v1View() {
        MetaV2 out = new MetaV2();
        out.schema = SCHEMA_V1;
        out.length = length;
        out.sha256 = sha256;
        out.kind = kind;
        out.mtimeMs = hasMtime() ? mtimeMs : 0L;
        out.mtimeSource = out.mtimeMs > 0L ? mtimeSource : null;
        out.takenMs = hasTaken() ? takenMs : 0L;
        out.takenSource = out.takenMs > 0L ? takenSource : null;
        out.tzOffsetMinutes = tzOffsetMinutes;
        return out;
    }

    // ------------------------------------------------------------------ API

    /** Read a legacy mgs-meta/1 sidecar (same rules as the old RemoteMeta.parse). */
    public static MetaV2 parseV1(byte[] raw) {
        if (raw == null || raw.length == 0 || raw.length > RemoteMeta.MAX_BYTES) {
            return null;
        }
        Object root;
        try {
            String text = new String(raw, StandardCharsets.UTF_8).trim();
            if (!text.startsWith("{") || !text.endsWith("}")) {
                return null;
            }
            root = JsonStrict.parse(text);
        } catch (RuntimeException bad) {
            return null;
        }
        if (!(root instanceof Map)) {
            return null;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) root;
        if (!SCHEMA_V1.equals(m.get("schema"))) {
            return null;
        }
        String mtimeSource = v1String(m.get("mtimeSource"));
        if (mtimeSource != null && "server".equalsIgnoreCase(mtimeSource)) {
            return null;
        }
        long mtimeMs = v1Long(m.get("mtimeMs"));
        long takenMs = v1Long(m.get("takenMs"));
        if (mtimeMs > 0L && !CaptureTimePriority.plausible(mtimeMs)) {
            return null;
        }
        if (takenMs > 0L && !CaptureTimePriority.plausible(takenMs)) {
            return null;
        }
        MetaV2 out = new MetaV2();
        out.schema = SCHEMA_V1;
        out.length = v1Long(m.get("length"), -1L);
        String sha = v1String(m.get("sha256"));
        out.sha256 = isSha256(sha) ? sha.toLowerCase(Locale.US) : (sha == null ? null : sha);
        out.mtimeMs = mtimeMs;
        out.mtimeSource = mtimeSource;
        out.takenMs = takenMs;
        out.takenSource = v1String(m.get("takenSource"));
        // v1 tzOffsetMinutes is unknown when absent (spec 5.2 / 4.7.7): never default to 0,
        // otherwise a v1 -> v2 upgrade would write a fake UTC offset and takenLocal.
        Object tzRaw = m.get("tzOffsetMinutes");
        if (tzRaw != null) {
            long tz = v1Long(tzRaw, Long.MIN_VALUE);
            if (tz >= -840L && tz <= 840L) {
                out.tzOffsetMinutes = (int) tz;
            }
        }
        Object video = m.get("video");
        out.kind = Boolean.TRUE.equals(video) ? "video" : "image";
        return out;
    }

    /** Dispatch parse by schema. Never throws. */
    public static Envelope parse(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return new Envelope(Status.MISSING, "not_found", null);
        }
        int probeLimit = Math.max(RemoteMeta.MAX_BYTES, MAX_BYTES);
        if (raw.length > probeLimit) {
            return new Envelope(Status.INVALID_SIZE, "invalid_size", null);
        }
        // Peek schema on the first 512 bytes (ASCII prefix is always enough for the schema key).
        String schemaPeek = peekSchema(raw);
        if (SCHEMA_V1.equals(schemaPeek)) {
            if (raw.length > RemoteMeta.MAX_BYTES) {
                return new Envelope(Status.INVALID_SIZE, "invalid_size", null);
            }
            MetaV2 v1 = parseV1(raw);
            return v1 == null ? new Envelope(Status.INVALID_FIELD, "bad_field", null)
                    : new Envelope(Status.OK, null, v1);
        }
        if (raw.length > MAX_BYTES) {
            return new Envelope(Status.INVALID_SIZE, "invalid_size", null);
        }
        Object root;
        try {
            root = JsonStrict.parseUtf8(raw);
        } catch (RuntimeException bad) {
            return new Envelope(Status.INVALID_JSON, "bad_json", null);
        }
        if (!(root instanceof Map)) {
            return new Envelope(Status.INVALID_JSON, "bad_json", null);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) root;
        Object schema = m.get("schema");
        if (!SCHEMA.equals(schema)) {
            return new Envelope(Status.UNKNOWN_SCHEMA, "bad_schema", null);
        }
        try {
            MetaV2 meta = fromMap(m);
            return new Envelope(Status.OK, null, meta);
        } catch (BadField e) {
            return new Envelope(Status.INVALID_FIELD, "bad_field", null);
        } catch (RuntimeException e) {
            return new Envelope(Status.INVALID_FIELD, "bad_field", null);
        }
    }

    private static String peekSchema(byte[] raw) {
        int limit = raw.length;
        if (limit > 512) {
            // The schema value may follow whitespace/other keys; scan up to the full 32768 sidecar cap.
            limit = Math.min(raw.length, MAX_BYTES);
        }
        String head = new String(raw, 0, limit, StandardCharsets.UTF_8);
        int idx = head.indexOf("\"schema\"");
        if (idx < 0) {
            return null;
        }
        int colon = head.indexOf(':', idx + 8);
        if (colon < 0) {
            return null;
        }
        int open = head.indexOf('"', colon + 1);
        if (open < 0) {
            return null;
        }
        int close = head.indexOf('"', open + 1);
        if (close < 0) {
            return null;
        }
        return head.substring(open + 1, close);
    }

    /** Visible for the shared-vector test: parse a v2 body and report the field error name. */
    static final class BadField extends Exception {
        BadField(String msg) {
            super(msg);
        }
    }

    /** Test hook: surface the exact bad field name. */
    static MetaV2 fromMapForTest(Map<String, Object> map) throws Exception {
        return fromMap(map);
    }

    private static MetaV2 fromMap(Map<String, Object> m) throws BadField {
        MetaV2 out = new MetaV2();
        Object schema = m.get("schema");
        if (!SCHEMA.equals(schema)) {
            throw new BadField("schema");
        }
        Long length = optLong(m.get("length"));
        if (length == null || length < 0L) {
            throw new BadField("length");
        }
        out.length = length;
        Object sha = m.get("sha256");
        if (!(sha instanceof String) || !isSha256((String) sha)) {
            throw new BadField("sha256");
        }
        out.sha256 = ((String) sha).toLowerCase(Locale.US);
        Object kind = m.get("kind");
        if (!(kind instanceof String) || !("image".equals(kind) || "video".equals(kind))) {
            throw new BadField("kind");
        }
        out.kind = (String) kind;
        Long mtime = optLong(m.get("mtimeMs"));
        Object mtimeSource = m.get("mtimeSource");
        if (m.containsKey("mtimeMs") || m.containsKey("mtimeSource")) {
            if (mtime == null || !CaptureTimePriority.plausible(mtime)) {
                throw new BadField("mtimeMs");
            }
            if (!(mtimeSource instanceof String) || "server".equalsIgnoreCase((String) mtimeSource)) {
                throw new BadField("mtimeSource");
            }
            out.mtimeMs = mtime;
            out.mtimeSource = (String) mtimeSource;
        }
        Long taken = optLong(m.get("takenMs"));
        if (m.containsKey("takenMs") || m.containsKey("takenSource")) {
            if (taken == null || !CaptureTimePriority.plausible(taken)) {
                throw new BadField("takenMs");
            }
            Object takenSource = m.get("takenSource");
            if (!(takenSource instanceof String) || "server".equalsIgnoreCase((String) takenSource)) {
                throw new BadField("takenSource");
            }
            out.takenMs = taken;
            out.takenSource = (String) takenSource;
        }
        if (m.containsKey("takenLocal")) {
            String local = str(m.get("takenLocal"), 32, "takenLocal");
            if (local != null && !local.isEmpty()) {
                long parsed = parseLocalStamp(local);
                if (parsed == 0L) {
                    throw new BadField("takenLocal");
                }
                out.takenLocal = local;
            }
        }
        if (m.containsKey("tzOffsetMinutes")) {
            Long tz = optLong(m.get("tzOffsetMinutes"));
            if (tz == null || tz < -840L || tz > 840L) {
                throw new BadField("tzOffsetMinutes");
            }
            out.tzOffsetMinutes = tz.intValue();
        }
        if (m.containsKey("media")) {
            out.media = parseMedia(m.get("media"));
        }
        if (m.containsKey("embedded")) {
            out.embedded = parseEmbedded(m.get("embedded"));
        }
        if (m.containsKey("gallery")) {
            out.gallery = parseGallery(m.get("gallery"));
        }
        Object gen = m.get("generator");
        if (!(gen instanceof Map)) {
            throw new BadField("generator");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> genMap = (Map<String, Object>) gen;
        Object backend = genMap.get("backend");
        Object version = genMap.get("version");
        if (!(backend instanceof String) || !(version instanceof String)
                || ((String) backend).length() > 64 || ((String) version).length() > 64) {
            throw new BadField("generator");
        }
        out.generatorBackend = (String) backend;
        out.generatorVersion = (String) version;
        Long written = optLong(m.get("writtenAtMs"));
        if (written == null) {
            throw new BadField("writtenAtMs");
        }
        out.writtenAtMs = written;
        if (m.containsKey("previousSchema")) {
            Object prev = m.get("previousSchema");
            if (!(prev instanceof String) || !SCHEMA_V1.equals(prev)) {
                throw new BadField("previousSchema");
            }
            out.previousSchema = (String) prev;
        }
        return out;
    }

    private static Media parseMedia(Object raw) throws BadField {
        if (!(raw instanceof Map)) {
            throw new BadField("media");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) raw;
        Media media = new Media();
        if (m.containsKey("width")) {
            Long w = optLong(m.get("width"));
            if (w == null || w < 1L || w > 1_000_000L) {
                throw new BadField("media.width");
            }
            media.width = w.intValue();
        }
        if (m.containsKey("height")) {
            Long h = optLong(m.get("height"));
            if (h == null || h < 1L || h > 1_000_000L) {
                throw new BadField("media.height");
            }
            media.height = h.intValue();
        }
        if (m.containsKey("durationMs")) {
            Long d = optLong(m.get("durationMs"));
            if (d == null || d < 0L) {
                throw new BadField("media.durationMs");
            }
            media.durationMs = d;
        }
        if (m.containsKey("rot")) {
            Long r = optLong(m.get("rot"));
            if (r == null || (r != 0L && r != 90L && r != 180L && r != 270L)) {
                throw new BadField("media.rot");
            }
            media.rot = r.intValue();
        }
        if (m.containsKey("orientation")) {
            Long o = optLong(m.get("orientation"));
            if (o == null || o < 1L || o > 8L) {
                throw new BadField("media.orientation");
            }
            media.orientation = o.intValue();
        }
        if (m.containsKey("format")) {
            String f = str(m.get("format"), 16, "media.format");
            if (f == null || f.isEmpty()) {
                throw new BadField("media.format");
            }
            media.format = f;
        }
        if (m.containsKey("video")) {
            Object v = m.get("video");
            if (!(v instanceof Boolean)) {
                throw new BadField("media.video");
            }
            media.video = (Boolean) v;
        }
        return media;
    }

    private static final java.util.Set<String> EXIF_STRINGS = new java.util.HashSet<>(java.util.Arrays.asList(
            "make", "model", "software", "dateTime", "dateTimeOriginal", "dateTimeDigitized",
            "offsetTime", "offsetTimeOriginal", "offsetTimeDigitized", "subsecTime",
            "subsecTimeOriginal", "subsecTimeDigitized", "exposureTime", "fNumber", "exposureBias",
            "focalLength", "fNumber", "lensMake", "lensModel", "lensSpecification", "artist", "copyright",
            "imageDescription", "userComment"));
    private static final java.util.Set<String> EXIF_INTS = new java.util.HashSet<>(java.util.Arrays.asList(
            "orientation", "resolutionUnit", "iso", "exposureProgram", "meteringMode",
            "focalLength35", "flash", "whiteBalance", "lightSource"));
    private static final java.util.Set<String> EXIF_NUMBERS = new java.util.HashSet<>(java.util.Arrays.asList(
            "xResolution", "yResolution"));
    private static final java.util.Set<String> EXIF_LONG_STRINGS = new java.util.HashSet<>(
            java.util.Arrays.asList("userComment", "imageDescription"));
    private static final java.util.Set<String> GPS_STRINGS = new java.util.HashSet<>(java.util.Arrays.asList(
            "timestamp", "datestamp", "processingMethod", "version", "mapDatum", "satellites",
            "status", "latRef", "lonRef", "altRef", "speedRef", "trackRef", "imgDirectionRef",
            "destLatRef", "destLonRef", "destBearingRef", "destDistanceRef",
            "areaInformation"));
    private static final java.util.Set<String> GPS_NUMBERS = new java.util.HashSet<>(java.util.Arrays.asList(
            "lat", "lon", "alt", "speed", "track", "imgDirection", "dop", "measureMode",
            "hPositioningError", "destLat", "destLon", "destBearing", "destDistance"));

    private static Embedded parseEmbedded(Object raw) throws BadField {
        if (!(raw instanceof Map)) {
            throw new BadField("embedded");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) raw;
        Embedded out = new Embedded();
        if (m.containsKey("exif")) {
            Object rawExif = m.get("exif");
            if (!(rawExif instanceof Map)) {
                throw new BadField("embedded.exif");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> em = (Map<String, Object>) rawExif;
            Exif exif = new Exif();
            for (Map.Entry<String, Object> e : em.entrySet()) {
                String key = e.getKey();
                Object value = e.getValue();
                if ("gps".equals(key)) {
                    if (!(value instanceof Map)) {
                        throw new BadField("gps");
                    }
                    @SuppressWarnings("unchecked")
                    Map<String, Object> gm = (Map<String, Object>) value;
                    for (Map.Entry<String, Object> g : gm.entrySet()) {
                        String gk = g.getKey();
                        Object gv = g.getValue();
                        if (GPS_STRINGS.contains(gk)) {
                            if (gv == null) continue;
                            if (!(gv instanceof String)) throw new BadField("gps." + gk);
                            exif.gpsStrings.put(gk, (String) gv);
                        } else if (GPS_NUMBERS.contains(gk)) {
                            if (gv == null) continue;
                            if (!(gv instanceof Number)) throw new BadField("gps." + gk);
                            double d = ((Number) gv).doubleValue();
                            if ("lat".equals(gk) && (d < -90.0 || d > 90.0)) throw new BadField("gps.lat");
                            if ("lon".equals(gk) && (d < -180.0 || d > 180.0)) throw new BadField("gps.lon");
                            exif.gpsNumbers.put(gk, d);
                        } else {
                            throw new BadField("gps key " + gk);
                        }
                    }
                } else if (EXIF_STRINGS.contains(key)) {
                    int limit = EXIF_LONG_STRINGS.contains(key) ? MAX_LONG_STRING_BYTES : MAX_STRING_BYTES;
                    String s = str(value, limit, key);
                    if (s != null) {
                        exif.strings.put(key, s);
                    }
                } else if (EXIF_INTS.contains(key)) {
                    Long v = optLong(value);
                    if (v == null) throw new BadField(key);
                    if ("orientation".equals(key) && (v < 1L || v > 8L)) throw new BadField(key);
                    exif.ints.put(key, v.intValue());
                } else if (EXIF_NUMBERS.contains(key)) {
                    if (value == null) continue;
                    if (!(value instanceof Number)) throw new BadField(key);
                    exif.numbers.put(key, ((Number) value).doubleValue());
                } else {
                    // Outside the whitelist: reject so a bad field never silently becomes "restorable".
                    throw new BadField("exif key " + key);
                }
            }
            out.exif = exif;
        }
        if (m.containsKey("xmpPresent")) {
            Object v = m.get("xmpPresent");
            if (!(v instanceof Boolean)) throw new BadField("xmpPresent");
            out.xmpPresent = (Boolean) v;
        }
        if (m.containsKey("xmpSha256")) {
            Object v = m.get("xmpSha256");
            if (v != null) {
                if (!(v instanceof String) || !isSha256((String) v)) throw new BadField("xmpSha256");
                out.xmpSha256 = ((String) v).toLowerCase(Locale.US);
            }
        }
        if (m.containsKey("iccPresent")) {
            Object v = m.get("iccPresent");
            if (!(v instanceof Boolean)) throw new BadField("iccPresent");
            out.iccPresent = (Boolean) v;
        }
        if (m.containsKey("iccSha256")) {
            Object v = m.get("iccSha256");
            if (v != null) {
                if (!(v instanceof String) || !isSha256((String) v)) throw new BadField("iccSha256");
                out.iccSha256 = ((String) v).toLowerCase(Locale.US);
            }
        }
        if (m.containsKey("iccProfile")) {
            String p = str(m.get("iccProfile"), 64, "iccProfile");
            if (p != null) out.iccProfile = p;
        }
        if (m.containsKey("mp4")) {
            Object rawMp4 = m.get("mp4");
            if (!(rawMp4 instanceof Map)) throw new BadField("mp4");
            @SuppressWarnings("unchecked")
            Map<String, Object> pm = (Map<String, Object>) rawMp4;
            Mp4 mp4 = new Mp4();
            for (Map.Entry<String, Object> e : pm.entrySet()) {
                String key = e.getKey();
                Object v = e.getValue();
                switch (key) {
                    case "creationTime": mp4.creationTime = str(v, 32, key); break;
                    case "modificationTime": mp4.modificationTime = str(v, 32, key); break;
                    case "timescale": mp4.timescale = optLong(v); if (mp4.timescale == null || mp4.timescale < 0) throw new BadField(key); break;
                    case "durationMs": mp4.durationMs = optLong(v); if (mp4.durationMs == null || mp4.durationMs < 0) throw new BadField(key); break;
                    case "title": mp4.title = str(v, MAX_STRING_BYTES, key); break;
                    case "artist": mp4.artist = str(v, MAX_STRING_BYTES, key); break;
                    case "comment": mp4.comment = str(v, MAX_LONG_STRING_BYTES, key); break;
                    case "album": mp4.album = str(v, MAX_STRING_BYTES, key); break;
                    case "date": mp4.date = str(v, 64, key); break;
                    case "encoder": mp4.encoder = str(v, MAX_STRING_BYTES, key); break;
                    case "location": mp4.location = str(v, 128, key); break;
                    case "language": mp4.language = str(v, 32, key); break;
                    case "videoWidth": {
                        Long w = optLong(v);
                        if (w == null || w < 1L || w > 1_000_000L) throw new BadField(key);
                        mp4.videoWidth = w.intValue();
                        break;
                    }
                    case "videoHeight": {
                        Long h = optLong(v);
                        if (h == null || h < 1L || h > 1_000_000L) throw new BadField(key);
                        mp4.videoHeight = h.intValue();
                        break;
                    }
                    case "rot": {
                        Long r = optLong(v);
                        if (r == null || (r != 0L && r != 90L && r != 180L && r != 270L)) throw new BadField(key);
                        mp4.rot = r.intValue();
                        break;
                    }
                    default:
                        throw new BadField("mp4 key " + key);
                }
            }
            out.mp4 = mp4;
        }
        return out;
    }

    private static Gallery parseGallery(Object raw) throws BadField {
        if (!(raw instanceof Map)) throw new BadField("gallery");
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) raw;
        Gallery g = new Gallery();
        for (Map.Entry<String, Object> e : m.entrySet()) {
            String key = e.getKey();
            Object v = e.getValue();
            switch (key) {
                case "mediaId": g.mediaId = nonNegative(v, key); break;
                case "serverId": g.serverId = str(v, 128, key); break;
                case "albumId": g.albumId = nonNegative(v, key); break;
                case "albumName": g.albumName = str(v, 256, key); break;
                case "description": g.description = str(v, 2048, key); break;
                case "isFavorite": {
                    if (!(v instanceof Boolean)) throw new BadField(key);
                    g.isFavorite = (Boolean) v;
                    break;
                }
                case "dateTakenMs":
                case "mixedDateTimeMs": {
                    Long t = optLong(v);
                    if (t == null || !CaptureTimePriority.plausible(t)) throw new BadField(key);
                    if ("dateTakenMs".equals(key)) g.dateTakenMs = t; else g.mixedDateTimeMs = t;
                    break;
                }
                case "width":
                case "height": {
                    Long d = optLong(v);
                    if (d == null || d < 0L || d > 1_000_000L) throw new BadField(key);
                    if ("width".equals(key)) g.width = d.intValue(); else g.height = d.intValue();
                    break;
                }
                case "localFlag": {
                    Long f = optLong(v);
                    if (f == null) throw new BadField(key);
                    g.localFlag = f.intValue();
                    break;
                }
                default:
                    throw new BadField("gallery key " + key);
            }
        }
        return g;
    }

    private static Long nonNegative(Object v, String key) throws BadField {
        Long n = optLong(v);
        if (n == null || n < 0L) throw new BadField(key);
        return n;
    }

    /** Accepts Long or Double that is an exact integer within the safe range; strings reject (except where noted). */
    private static Long optLong(Object v) {
        if (v == null) return null;
        if (v instanceof Long) return (Long) v;
        if (v instanceof Integer) return ((Integer) v).longValue();
        if (v instanceof Double) {
            double d = (Double) v;
            if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d)) return null;
            // Safe range: integer values strictly below 2^53 (9007199254740992).
            if (Math.abs(d) > 9007199254740991.0) return null;
            return (long) d;
        }
        if (v instanceof String) {
            String s = ((String) v).trim();
            if (s.isEmpty()) return null;
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static String str(Object v, int maxBytes, String key) throws BadField {
        if (v == null) return null;
        if (!(v instanceof String)) throw new BadField(key);
        String s = (String) v;
        if (utf8Length(s) > maxBytes) throw new BadField(key);
        return s;
    }

    private static String v1String(Object v) {
        return v instanceof String ? (String) v : null;
    }

    private static long v1Long(Object v) {
        return v1Long(v, 0L);
    }

    private static long v1Long(Object v, long fallback) {
        if (v instanceof Long) return (Long) v;
        if (v instanceof String) {
            try {
                return Long.parseLong((String) v);
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        if (v instanceof Double) {
            double d = (Double) v;
            if (d == Math.rint(d)) return (long) d;
        }
        return fallback;
    }

    // ------------------------------------------------------------------ format

    /** Serialize to the canonical single-line UTF-8 JSON (with trailing LF); null when invalid or > MAX_BYTES. */
    public String format() {
        StringBuilder out = new StringBuilder(512);
        if (!isValidForWrite()) {
            return null;
        }
        out.append("{\"schema\":");
        JsonStrict.appendString(out, SCHEMA);
        out.append(",\"length\":").append(length);
        out.append(",\"sha256\":");
        JsonStrict.appendString(out, sha256.toLowerCase(Locale.US));
        out.append(",\"kind\":");
        JsonStrict.appendString(out, kind);
        if (hasMtime() && mtimeSource != null && !"server".equalsIgnoreCase(mtimeSource)) {
            out.append(",\"mtimeMs\":");
            JsonStrict.appendString(out, Long.toString(mtimeMs));
            out.append(",\"mtimeSource\":");
            JsonStrict.appendString(out, mtimeSource);
        }
        if (hasTaken() && takenSource != null && !"server".equalsIgnoreCase(takenSource)) {
            out.append(",\"takenMs\":");
            JsonStrict.appendString(out, Long.toString(takenMs));
            out.append(",\"takenSource\":");
            JsonStrict.appendString(out, takenSource);
        }
        if (takenLocal != null && !takenLocal.isEmpty()) {
            out.append(",\"takenLocal\":");
            JsonStrict.appendString(out, takenLocal);
        }
        if (tzOffsetMinutes != null && tzOffsetMinutes >= -840 && tzOffsetMinutes <= 840) {
            out.append(",\"tzOffsetMinutes\":").append(tzOffsetMinutes);
        }
        if (media != null) {
            StringBuilder m = new StringBuilder();
            boolean mFirst = true;
            if (media.width != null && media.width >= 1) {
                if (!mFirst) m.append(',');
                mFirst = false;
                JsonStrict.appendString(m, "width");
                m.append(':').append(media.width);
            }
            if (media.height != null && media.height >= 1) {
                if (!mFirst) m.append(',');
                mFirst = false;
                JsonStrict.appendString(m, "height");
                m.append(':').append(media.height);
            }
            if (media.durationMs != null && media.durationMs >= 0L) {
                if (!mFirst) m.append(',');
                mFirst = false;
                JsonStrict.appendString(m, "durationMs");
                m.append(':').append(media.durationMs);
            }
            if (media.rot != null && (media.rot == 0 || media.rot == 90 || media.rot == 180
                    || media.rot == 270)) {
                if (!mFirst) m.append(',');
                mFirst = false;
                JsonStrict.appendString(m, "rot");
                m.append(':').append(media.rot);
            }
            if (media.orientation != null && media.orientation >= 1 && media.orientation <= 8) {
                if (!mFirst) m.append(',');
                mFirst = false;
                JsonStrict.appendString(m, "orientation");
                m.append(':').append(media.orientation);
            }
            if (media.format != null && !media.format.isEmpty() && utf8Length(media.format) <= 16) {
                if (!mFirst) m.append(',');
                mFirst = false;
                JsonStrict.appendString(m, "format");
                m.append(':');
                JsonStrict.appendString(m, media.format);
            }
            Boolean video = media.video != null ? media.video : Boolean.valueOf("video".equals(kind));
            if (!mFirst) m.append(',');
            JsonStrict.appendString(m, "video");
            m.append(':').append(video);
            out.append(",\"media\":{").append(m).append('}');
        }
        if (embedded != null && !embedded.isEmpty()) {
            String emb = formatEmbedded(embedded);
            if (emb == null) return null;
            out.append(",\"embedded\":").append(emb);
        }
        if (gallery != null && !gallery.isEmpty()) {
            String gal = formatGallery(gallery);
            if (gal == null) return null;
            out.append(",\"gallery\":").append(gal);
        }
        out.append(",\"generator\":{\"backend\":");
        JsonStrict.appendString(out, generatorBackend == null ? "java" : generatorBackend);
        out.append(",\"version\":");
        JsonStrict.appendString(out, generatorVersion == null ? "" : generatorVersion);
        out.append("},\"writtenAtMs\":");
        JsonStrict.appendString(out, Long.toString(writtenAtMs));
        if (previousSchema != null && SCHEMA_V1.equals(previousSchema)) {
            out.append(",\"previousSchema\":");
            JsonStrict.appendString(out, previousSchema);
        }
        out.append("}\n");
        String result = out.toString();
        return utf8Length(result) <= MAX_BYTES ? result : null;
    }

    private static String formatEmbedded(Embedded e) {
        StringBuilder out = new StringBuilder();
        out.append('{');
        boolean first = true;
        if (e.exif != null) {
            StringBuilder ex = new StringBuilder();
            ex.append('{');
            boolean exFirst = true;
            for (Map.Entry<String, String> s : e.exif.strings.entrySet()) {
                int limit = EXIF_LONG_STRINGS.contains(s.getKey()) ? MAX_LONG_STRING_BYTES : MAX_STRING_BYTES;
                if (s.getValue() == null || utf8Length(s.getValue()) > limit) continue;
                if (!exFirst) ex.append(',');
                exFirst = false;
                JsonStrict.appendString(ex, s.getKey());
                ex.append(':');
                JsonStrict.appendString(ex, s.getValue());
            }
            for (Map.Entry<String, Integer> i : e.exif.ints.entrySet()) {
                if (!exFirst) ex.append(',');
                exFirst = false;
                JsonStrict.appendString(ex, i.getKey());
                ex.append(':').append(i.getValue());
            }
            for (Map.Entry<String, Double> n : e.exif.numbers.entrySet()) {
                if (n.getValue() == null) continue;
                if (!exFirst) ex.append(',');
                exFirst = false;
                JsonStrict.appendString(ex, n.getKey());
                ex.append(':').append(formatNumber(n.getValue()));
            }
            if (!e.exif.gpsStrings.isEmpty() || !e.exif.gpsNumbers.isEmpty()) {
                if (!exFirst) ex.append(',');
                JsonStrict.appendString(ex, "gps");
                ex.append(":{");
                boolean gFirst = true;
                for (Map.Entry<String, Double> gn : e.exif.gpsNumbers.entrySet()) {
                    if (gn.getValue() == null) continue;
                    if (!gFirst) ex.append(',');
                    gFirst = false;
                    JsonStrict.appendString(ex, gn.getKey());
                    ex.append(':').append(formatNumber(gn.getValue()));
                }
                for (Map.Entry<String, String> gs : e.exif.gpsStrings.entrySet()) {
                    if (gs.getValue() == null) continue;
                    if (!gFirst) ex.append(',');
                    gFirst = false;
                    JsonStrict.appendString(ex, gs.getKey());
                    ex.append(':');
                    JsonStrict.appendString(ex, gs.getValue());
                }
                ex.append('}');
            }
            ex.append('}');
            if (ex.length() > 2) {
                if (!first) out.append(',');
                first = false;
                JsonStrict.appendString(out, "exif");
                out.append(':').append(ex);
            }
        }
        if (e.xmpPresent != null || e.xmpSha256 != null) {
            if (!first) out.append(',');
            first = false;
            JsonStrict.appendString(out, "xmpPresent");
            out.append(':').append(Boolean.TRUE.equals(e.xmpPresent));
            if (e.xmpSha256 != null && isSha256(e.xmpSha256)) {
                out.append(',');
                JsonStrict.appendString(out, "xmpSha256");
                out.append(':');
                JsonStrict.appendString(out, e.xmpSha256.toLowerCase(Locale.US));
            }
        }
        if (e.iccPresent != null || e.iccSha256 != null || e.iccProfile != null) {
            if (!first) out.append(',');
            first = false;
            JsonStrict.appendString(out, "iccPresent");
            out.append(':').append(Boolean.TRUE.equals(e.iccPresent));
            if (e.iccSha256 != null && isSha256(e.iccSha256)) {
                out.append(',');
                JsonStrict.appendString(out, "iccSha256");
                out.append(':');
                JsonStrict.appendString(out, e.iccSha256.toLowerCase(Locale.US));
            }
            if (e.iccProfile != null && utf8Length(e.iccProfile) <= 64) {
                out.append(',');
                JsonStrict.appendString(out, "iccProfile");
                out.append(':');
                JsonStrict.appendString(out, e.iccProfile);
            }
        }
        if (e.mp4 != null) {
            StringBuilder mp = new StringBuilder();
            mp.append('{');
            boolean pFirst = true;
            pFirst = appendStrField(mp, pFirst, "creationTime", e.mp4.creationTime, 32);
            pFirst = appendStrField(mp, pFirst, "modificationTime", e.mp4.modificationTime, 32);
            if (e.mp4.timescale != null && e.mp4.timescale >= 0) {
                if (!pFirst) mp.append(',');
                pFirst = false;
                JsonStrict.appendString(mp, "timescale");
                mp.append(':').append(e.mp4.timescale);
            }
            if (e.mp4.durationMs != null && e.mp4.durationMs >= 0) {
                if (!pFirst) mp.append(',');
                pFirst = false;
                JsonStrict.appendString(mp, "durationMs");
                mp.append(':').append(e.mp4.durationMs);
            }
            pFirst = appendStrField(mp, pFirst, "title", e.mp4.title, MAX_STRING_BYTES);
            pFirst = appendStrField(mp, pFirst, "artist", e.mp4.artist, MAX_STRING_BYTES);
            pFirst = appendStrField(mp, pFirst, "comment", e.mp4.comment, MAX_LONG_STRING_BYTES);
            pFirst = appendStrField(mp, pFirst, "album", e.mp4.album, MAX_STRING_BYTES);
            pFirst = appendStrField(mp, pFirst, "date", e.mp4.date, 64);
            pFirst = appendStrField(mp, pFirst, "encoder", e.mp4.encoder, MAX_STRING_BYTES);
            pFirst = appendStrField(mp, pFirst, "location", e.mp4.location, 128);
            pFirst = appendStrField(mp, pFirst, "language", e.mp4.language, 32);
            if (e.mp4.videoWidth != null && e.mp4.videoWidth >= 1) {
                if (!pFirst) mp.append(',');
                pFirst = false;
                JsonStrict.appendString(mp, "videoWidth");
                mp.append(':').append(e.mp4.videoWidth);
            }
            if (e.mp4.videoHeight != null && e.mp4.videoHeight >= 1) {
                if (!pFirst) mp.append(',');
                pFirst = false;
                JsonStrict.appendString(mp, "videoHeight");
                mp.append(':').append(e.mp4.videoHeight);
            }
            if (e.mp4.rot != null && (e.mp4.rot == 0 || e.mp4.rot == 90 || e.mp4.rot == 180 || e.mp4.rot == 270)) {
                if (!pFirst) mp.append(',');
                JsonStrict.appendString(mp, "rot");
                mp.append(':').append(e.mp4.rot);
            }
            mp.append('}');
            if (mp.length() > 2) {
                if (!first) out.append(',');
                first = false;
                JsonStrict.appendString(out, "mp4");
                out.append(':').append(mp);
            }
        }
        out.append('}');
        return out.length() <= 2 ? null : out.toString();
    }

    private static boolean appendStrField(StringBuilder sb, boolean first, String key, String value, int limit) {
        if (value == null || value.isEmpty() || utf8Length(value) > limit) return first;
        if (!first) sb.append(',');
        JsonStrict.appendString(sb, key);
        sb.append(':');
        JsonStrict.appendString(sb, value);
        return false;
    }

    private static String formatNumber(double d) {
        return MetaJson.formatNumber(d);
    }

    private static String formatGallery(Gallery g) {
        StringBuilder out = new StringBuilder();
        out.append('{');
        boolean first = true;
        if (g.mediaId != null && g.mediaId >= 0) {
            if (!first) out.append(',');
            first = false;
            JsonStrict.appendString(out, "mediaId");
            out.append(':').append(g.mediaId);
        }
        first = appendStrField(out, first, "serverId", g.serverId, 128);
        if (g.albumId != null && g.albumId >= 0) {
            if (!first) out.append(',');
            first = false;
            JsonStrict.appendString(out, "albumId");
            out.append(':').append(g.albumId);
        }
        first = appendStrField(out, first, "albumName", g.albumName, 256);
        first = appendStrField(out, first, "description", g.description, 2048);
        if (g.isFavorite != null) {
            if (!first) out.append(',');
            first = false;
            JsonStrict.appendString(out, "isFavorite");
            out.append(':').append(g.isFavorite);
        }
        if (g.dateTakenMs != null && CaptureTimePriority.plausible(g.dateTakenMs)) {
            if (!first) out.append(',');
            first = false;
            JsonStrict.appendString(out, "dateTakenMs");
            out.append(':');
            JsonStrict.appendString(out, Long.toString(g.dateTakenMs));
        }
        if (g.mixedDateTimeMs != null && CaptureTimePriority.plausible(g.mixedDateTimeMs)) {
            if (!first) out.append(',');
            first = false;
            JsonStrict.appendString(out, "mixedDateTimeMs");
            out.append(':');
            JsonStrict.appendString(out, Long.toString(g.mixedDateTimeMs));
        }
        if (g.width != null && g.width >= 0) {
            if (!first) out.append(',');
            first = false;
            JsonStrict.appendString(out, "width");
            out.append(':').append(g.width);
        }
        if (g.height != null && g.height >= 0) {
            if (!first) out.append(',');
            first = false;
            JsonStrict.appendString(out, "height");
            out.append(':').append(g.height);
        }
        if (g.localFlag != null) {
            if (!first) out.append(',');
            JsonStrict.appendString(out, "localFlag");
            out.append(':').append(g.localFlag);
        }
        out.append('}');
        return out.length() <= 2 ? null : out.toString();
    }

    public boolean isValidForWrite() {
        if (length < 0L || length > JsonStrict.MAX_SAFE_INT) return false;
        if (!isSha256(sha256)) return false;
        if (!"image".equals(kind) && !"video".equals(kind)) return false;
        if (mtimeMs > 0L) {
            if (!hasMtime() || mtimeSource == null || "server".equalsIgnoreCase(mtimeSource)) return false;
        }
        if (takenMs > 0L) {
            if (!hasTaken() || takenSource == null || "server".equalsIgnoreCase(takenSource)) return false;
        }
        if (writtenAtMs <= 0L) return false;
        if (utf8Length(generatorBackend == null ? "java" : generatorBackend) > 64) return false;
        if (utf8Length(generatorVersion == null ? "" : generatorVersion) > 64) return false;
        if (embedded != null && !embedded.isEmpty()) {
            try {
                String emb = formatEmbedded(embedded);
                if (emb == null || utf8Length(emb) > EMBEDDED_MAX_BYTES) return false;
            } catch (RuntimeException e) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ helpers

    public static boolean isSha256(String value) {
        if (value == null || value.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) return false;
        }
        return true;
    }

    /** True when the value is 64 hex digits; the written form is always lowercase. */
    public static boolean isSha256StrictLower(String value) {
        if (value == null || value.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    public static int utf8Length(String value) {
        return value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
    }

    /** Format epoch ms as local wall clock "YYYY-MM-DD HH:MM:SS" in the given zone; "" when not plausible. */
    public static String formatLocalStamp(long epochMs, TimeZone zone) {
        if (!CaptureTimePriority.plausible(epochMs)) return "";
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                Locale.US);
        fmt.setTimeZone(zone == null ? TimeZone.getDefault() : zone);
        return fmt.format(new java.util.Date(epochMs));
    }

    /** Parse "YYYY-MM-DD HH:MM:SS" years 1970..2200 into local wall-clock fields; 0 when malformed. */
    public static long parseLocalStamp(String value) {
        if (value == null || value.length() != 19) return 0L;
        if (value.charAt(4) != '-' || value.charAt(7) != '-' || value.charAt(10) != ' '
                || value.charAt(13) != ':' || value.charAt(16) != ':') return 0L;
        try {
            int year = Integer.parseInt(value.substring(0, 4));
            int month = Integer.parseInt(value.substring(5, 7));
            int day = Integer.parseInt(value.substring(8, 10));
            int hour = Integer.parseInt(value.substring(11, 13));
            int minute = Integer.parseInt(value.substring(14, 16));
            int second = Integer.parseInt(value.substring(17, 19));
            if (year < 1970 || year > 2200 || month < 1 || month > 12 || day < 1 || day > 31
                    || hour < 0 || hour > 23 || minute < 0 || minute > 59 || second < 0 || second > 59) {
                return 0L;
            }
            // Return a non-zero marker encoding the fields as a pseudo epoch (for plausibility only).
            java.util.Calendar cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            cal.clear();
            cal.set(year, month - 1, day, hour, minute, second);
            return cal.getTimeInMillis() == 0L ? 1L : cal.getTimeInMillis();
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    /** Media path classification. Returns "image"/"video"/null (never write a sidecar for unknown kinds). */
    public static String kindOfFileName(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        if (dot < 0) return null;
        String ext = lower.substring(dot + 1);
        switch (ext) {
            case "jpg": case "jpeg": case "png": case "gif": case "webp":
            case "bmp": case "heic": case "heif": case "avif": case "dng":
                return "image";
            case "mp4": case "m4v": case "mov": case "3gp": case "3gpp":
            case "mkv": case "webm": case "avi": case "mpeg": case "mpg":
                return "video";
            default:
                return null;
        }
    }

    /** Format token per section 4.3. */
    public static String formatOfFileName(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        String ext = dot < 0 ? "" : lower.substring(dot + 1);
        switch (ext) {
            case "jpg": case "jpeg": return "jpeg";
            case "heic": case "heif": return "heic";
            case "png": return "png";
            case "webp": return "webp";
            case "gif": return "gif";
            case "bmp": return "bmp";
            case "avif": return "avif";
            case "dng": return "dng";
            case "mp4": case "m4v": return "mp4";
            case "mov": return "quicktime";
            case "3gp": case "3gpp": return "3gp";
            case "mkv": return "mkv";
            case "webm": return "webm";
            case "avi": return "avi";
            case "mpeg": case "mpg": return "mpeg";
            default: return "";
        }
    }

    /** len+sha256 binding check against the actual original bytes. */
    public boolean bindsTo(long actualLength, String actualSha256) {
        return actualSha256 != null && isSha256(actualSha256)
                && actualLength == length
                && actualSha256.toLowerCase(Locale.US).equals(sha256);
    }

    /** SHA-256 of a file (lowercase hex); null when unreadable. */
    public static String sha256Of(File file) {
        if (file == null || !file.isFile()) return null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new FileInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    digest.update(buffer, 0, n);
                }
            }
            return hex(digest.digest());
        } catch (Exception e) {
            return null;
        }
    }

    public static String hex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] result = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            result[i * 2] = digits[value >>> 4];
            result[i * 2 + 1] = digits[value & 0x0f];
        }
        return new String(result);
    }

    /** Minimal JSON for metadata_v2_state.json / RESTORE results. */
    public static String quote(String value) {
        if (value == null) return "null";
        StringBuilder sb = new StringBuilder(value.length() + 2);
        JsonStrict.appendString(sb, value);
        return sb.toString();
    }

    public static List<String> toList(java.util.Collection<String> values) {
        return values == null ? new ArrayList<>() : new ArrayList<>(values);
    }

    static byte[] readAll(InputStream in, int max) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (out.size() + n > max) {
                    return null;
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }
}
