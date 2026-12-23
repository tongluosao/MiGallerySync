package com.tongluosao.gallerysync.core;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Pure-Java MP4/MOV metadata probe (mgs-meta/2 embedded.mp4 + media).
 * Read-only box walker: mvhd, tkhd, mdhd, udta/meta/ilst, and ©-ilst free-form tags.
 * Never decodes media data; bounded to the moov box.
 */
final class Mp4Info {

    static final class Info {
        Long width;
        Long height;
        Long durationMs;
        Integer rotation;
        String creationTime;
        String modificationTime;
        Long timescale;
        String title;
        String artist;
        String comment;
        String album;
        String date;
        String encoder;
        String location;
        String language;
        Integer videoWidth;
        Integer videoHeight;
    }

    private static final long EPOCH_1904_TO_1970_SECONDS = 2082844800L;
    private static final int MAX_MOOV = 32 * 1024 * 1024;
    private static final int MAX_TEXT = 1024;

    private Mp4Info() {}

    static Info read(File file) {
        if (file == null || !file.isFile() || file.length() < 16) return null;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            Info info = new Info();
            boolean foundMoov = false;
            long pos = 0;
            long length = raf.length();
            while (pos + 8 <= length) {
                raf.seek(pos);
                long size = raf.readInt() & 0xFFFFFFFFL;
                byte[] t = new byte[4];
                raf.readFully(t);
                String type = new String(t, StandardCharsets.ISO_8859_1);
                long header = 8;
                if (size == 1) {
                    if (pos + 16 > length) break;
                    size = raf.readLong();
                    header = 16;
                } else if (size == 0) {
                    size = length - pos;
                }
                if (size < header || pos + size > length) break;
                if ("moov".equals(type)) {
                    foundMoov = true;
                    long end = pos + size;
                    if (end - pos - header > MAX_MOOV) end = pos + header + MAX_MOOV;
                    walkMoov(raf, pos + header, end, info);
                    break;
                }
                pos += size;
            }
            if (!foundMoov) return null;
            return info.width == null && info.durationMs == null && info.creationTime == null
                    && info.title == null && info.videoWidth == null ? null : info;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static void walkMoov(RandomAccessFile raf, long start, long end, Info info) throws IOException {
        long pos = start;
        while (pos + 8 <= end) {
            Box b = boxAt(raf, pos, end);
            if (b == null) break;
            switch (b.type) {
                case "mvhd":
                    readMvhd(raf, b.body, b.end, info);
                    break;
                case "trak":
                    readTrak(raf, b.body, b.end, info);
                    break;
                case "udta":
                    readUdta(raf, b.body, b.end, info);
                    break;
                case "meta":
                    readMeta(raf, b.body, b.end, info);
                    break;
                default:
                    break;
            }
            pos = b.end;
        }
    }

    private static Box boxAt(RandomAccessFile raf, long pos, long limit) throws IOException {
        if (pos + 8 > limit) return null;
        raf.seek(pos);
        long size = raf.readInt() & 0xFFFFFFFFL;
        byte[] t = new byte[4];
        raf.readFully(t);
        String type = new String(t, StandardCharsets.ISO_8859_1);
        long header = 8;
        if (size == 1) {
            if (pos + 16 > limit) return null;
            size = raf.readLong();
            header = 16;
        } else if (size == 0) {
            size = limit - pos;
        }
        if (size < header || pos + size > limit) return null;
        Box b = new Box();
        b.type = type;
        b.body = pos + header;
        b.end = pos + size;
        return b;
    }

    private static final class Box {
        String type;
        long body;
        long end;
    }

    private static void readMvhd(RandomAccessFile raf, long start, long end, Info info) throws IOException {
        if (start + 4 > end) return;
        raf.seek(start);
        int version = raf.readUnsignedByte();
        raf.skipBytes(3);
        long created;
        long modified;
        long timescale;
        long duration;
        if (version == 1) {
            if (start + 32 > end) return;
            created = raf.readLong();
            modified = raf.readLong();
            timescale = raf.readInt() & 0xFFFFFFFFL;
            duration = raf.readLong();
        } else {
            if (start + 20 > end) return;
            created = raf.readInt() & 0xFFFFFFFFL;
            modified = raf.readInt() & 0xFFFFFFFFL;
            timescale = raf.readInt() & 0xFFFFFFFFL;
            duration = raf.readInt() & 0xFFFFFFFFL;
        }
        info.creationTime = isoUtc(created);
        info.modificationTime = isoUtc(modified);
        if (timescale > 0) {
            info.timescale = timescale;
            if (duration > 0 && duration != 0xFFFFFFFFL) {
                long ms = (long) ((duration * 1000.0) / timescale);
                if (ms >= 0) info.durationMs = ms;
            }
        }
    }

    private static void readTrak(RandomAccessFile raf, long start, long end, Info info) throws IOException {
        long pos = start;
        boolean isVideo = false;
        Integer tw = null;
        Integer th = null;
        Integer rot = null;
        while (pos + 8 <= end) {
            Box b = boxAt(raf, pos, end);
            if (b == null) break;
            if ("tkhd".equals(b.type)) {
                if (b.body + 4 <= b.end) {
                    raf.seek(b.body);
                    int version = raf.readUnsignedByte();
                    raf.skipBytes(3);
                    // Version 1 widens creation, modification and duration by four bytes each.
                    long matrixOff = b.body + (version == 1 ? 52 : 40);
                    long wOff = matrixOff + 36;
                    if (version <= 1 && wOff + 8 <= b.end) {
                        raf.seek(matrixOff);
                        int a = raf.readInt();
                        int b1 = raf.readInt();
                        raf.skipBytes(4);
                        int c = raf.readInt();
                        int d = raf.readInt();
                        // Signed 16.16 coefficients, clockwise degrees. Skip non-orthogonal transforms.
                        if (a > 0 && b1 == 0 && c == 0 && d > 0) rot = 0;
                        else if (a == 0 && b1 > 0 && c < 0 && d == 0) rot = 90;
                        else if (a < 0 && b1 == 0 && c == 0 && d < 0) rot = 180;
                        else if (a == 0 && b1 < 0 && c > 0 && d == 0) rot = 270;
                        raf.seek(wOff);
                        long w = raf.readInt() & 0xFFFFFFFFL;
                        long h = raf.readInt() & 0xFFFFFFFFL;
                        int pw = (int) (w >>> 16);
                        int ph = (int) (h >>> 16);
                        if (pw > 0 && ph > 0) {
                            tw = pw;
                            th = ph;
                        }
                    }
                }
            } else if ("mdia".equals(b.type)) {
                long p = b.body;
                while (p + 8 <= b.end) {
                    Box m = boxAt(raf, p, b.end);
                    if (m == null) break;
                    if ("hdlr".equals(m.type) && m.body + 12 <= m.end) {
                        raf.seek(m.body + 8);
                        byte[] h = new byte[4];
                        raf.readFully(h);
                        if ("vide".equals(new String(h, StandardCharsets.ISO_8859_1))) isVideo = true;
                    } else if ("mdhd".equals(m.type)) {
                        readMdhd(raf, m.body, m.end, info);
                    }
                    p = m.end;
                }
            } else if ("udta".equals(b.type)) {
                readUdta(raf, b.body, b.end, info);
            } else if ("meta".equals(b.type)) {
                readMeta(raf, b.body, b.end, info);
            }
            pos = b.end;
        }
        if (isVideo && tw != null) {
            if (info.videoWidth == null) info.videoWidth = tw;
            if (info.videoHeight == null) info.videoHeight = th;
            if (info.width == null) info.width = (long) tw;
            if (info.height == null) info.height = (long) th;
            if (info.rotation == null && rot != null) info.rotation = rot;
        }
    }

    private static void readMdhd(RandomAccessFile raf, long start, long end, Info info) throws IOException {
        if (start + 4 > end) return;
        raf.seek(start);
        int version = raf.readUnsignedByte();
        raf.skipBytes(3);
        long langOff = version == 1 ? start + 4 + 8 + 8 + 4 + 8 : start + 4 + 4 + 4 + 4 + 4;
        if (langOff + 2 > end) return;
        raf.seek(langOff);
        int lang = raf.readUnsignedShort();
        if (lang == 0 || (lang & 0x8000) != 0) return;
        char c1 = (char) (((lang >> 10) & 0x1F) + 0x60);
        char c2 = (char) (((lang >> 5) & 0x1F) + 0x60);
        char c3 = (char) ((lang & 0x1F) + 0x60);
        String s = ("" + c1 + c2 + c3).trim();
        if (s.length() == 3 && info.language == null) info.language = s;
    }

    private static void readUdta(RandomAccessFile raf, long start, long end, Info info) throws IOException {
        long pos = start;
        while (pos + 8 <= end) {
            Box b = boxAt(raf, pos, end);
            if (b == null) break;
            if ("meta".equals(b.type)) {
                readMeta(raf, b.body, b.end, info);
            } else if (b.type.startsWith("\u00a9") || b.type.startsWith("\uFFFD\uFFFD\u00a9")) {
                readDirectText(raf, b, info);
            }
            pos = b.end;
        }
    }

    private static void readDirectText(RandomAccessFile raf, Box b, Info info) throws IOException {
        int len = (int) Math.min(b.end - b.body, MAX_TEXT);
        if (len <= 0) return;
        byte[] raw = new byte[len];
        raf.seek(b.body);
        raf.readFully(raw);
        String text = decodeText(raw);
        if (text == null || text.isEmpty()) return;
        String key = b.type.length() == 4 ? b.type.substring(1) : b.type;
        applyText(key, text, info);
    }

    private static void readMeta(RandomAccessFile raf, long start, long end, Info info) throws IOException {
        // meta is a FullBox in ISO BMFF: 4 bytes version/flags; some writers omit it.
        long pos = start;
        if (pos + 8 <= end) {
            Box probe = boxAt(raf, pos, end);
            if (probe == null || "hdlr".equals(probe.type)) {
                pos = pos + 4;
            }
        }
        while (pos + 8 <= end) {
            Box b = boxAt(raf, pos, end);
            if (b == null) break;
            if ("ilst".equals(b.type)) {
                readIlst(raf, b.body, b.end, info);
            } else if ("udta".equals(b.type)) {
                readUdta(raf, b.body, b.end, info);
            }
            pos = b.end;
        }
    }

    private static void readIlst(RandomAccessFile raf, long start, long end, Info info) throws IOException {
        long pos = start;
        while (pos + 8 <= end) {
            Box item = boxAt(raf, pos, end);
            if (item == null) break;
            String key = item.type;
            // item contains one or more data boxes
            long dpos = item.body;
            while (dpos + 8 <= item.end) {
                Box data = boxAt(raf, dpos, item.end);
                if (data == null) break;
                if ("data".equals(data.type) && data.end - data.body > 8) {
                    int len = (int) Math.min(data.end - (data.body + 8), MAX_TEXT);
                    if (len > 0) {
                        byte[] raw = new byte[len];
                        raf.seek(data.body + 8);
                        raf.readFully(raw);
                        String text = decodeText(raw);
                        if (text != null && !text.isEmpty()) {
                            applyText(normalizeKey(key), text, info);
                        }
                    }
                }
                dpos = data.end;
            }
            pos = item.end;
        }
    }

    private static String normalizeKey(String key) {
        if (key == null) return "";
        if (key.startsWith("\u00a9")) return key.substring(1);
        // Latin-1 0xA9 read as U+FFFD in some JVMs when the box type came from raw bytes
        if (key.length() == 4 && (key.charAt(0) == 0xA9 || key.charAt(0) == '\uFFFD')) {
            return key.substring(1);
        }
        return key;
    }

    private static void applyText(String key, String text, Info info) {
        switch (key) {
            case "title": if (info.title == null) info.title = text; break;
            case "ART": if (info.artist == null) info.artist = text; break;
            case "cmt": if (info.comment == null) info.comment = text; break;
            case "alb": if (info.album == null) info.album = text; break;
            case "day": if (info.date == null) info.date = text; break;
            case "\u00b0\u00bf": /* encd */ if (info.encoder == null) info.encoder = text; break;
            case "encd": if (info.encoder == null) info.encoder = text; break;
            case "\u00a9too": if (info.encoder == null) info.encoder = text; break;
            case "too": if (info.encoder == null) info.encoder = text; break;
            default:
                if (key.startsWith("\u00a9") && info.encoder == null && "too".equals(key.substring(1))) info.encoder = text;
                break;
        }
    }

    private static String decodeText(byte[] raw) {
        if (raw == null || raw.length == 0) return null;
        // UTF-8/ASCII
        try {
            String s = new String(raw, StandardCharsets.UTF_8).trim();
            if (!s.isEmpty()) return s;
        } catch (RuntimeException ignored) {
            // fall through
        }
        return null;
    }

    private static String isoUtc(long secondsSince1904) {
        if (secondsSince1904 <= 0 || secondsSince1904 == 0xFFFFFFFFL) return null;
        long epochSeconds = secondsSince1904 - EPOCH_1904_TO_1970_SECONDS;
        long ms = epochSeconds * 1000L;
        if (!CaptureTimePriority.plausible(ms)) return null;
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date(ms));
    }
}
