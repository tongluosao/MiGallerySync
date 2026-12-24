package com.tongluosao.gallerysync.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persistent store for lightweight metadata retries (spec 10.6, J8).
 *
 * <p>Entries survive process restarts so a verified original that only needs its sidecar restore
 * (EXIF/mtime/gallery row) is retried without downloading the original again. File layout:
 * {@code <data>/webdav_sync/meta_retries.json}, atomic write, bounded to 2000 entries per target.
 */
final class MetaRetryStore {

    static final int MAX_ENTRIES = 2000;

    static final class Entry {
        String remotePath;
        String target;
        String localPath;
        String displayName;
        long actualLength;
        String actualSha256;
        String localSha256;
        long localLength;
        byte[] sidecar;
        String rowId;
        String sha1;
        int attempts;
        long nextAtMs;
        /** Terminal metadata-restore failure: keep the record visible but never retry it (F15). */
        boolean exhausted;
    }

    private MetaRetryStore() {
    }

    static File file(File dataDir) {
        if (dataDir == null) return null;
        return new File(new File(dataDir, "webdav_sync"), "meta_retries.json");
    }

    /** Load entries for one target. Corrupt/missing files yield an empty list. */
    static List<Entry> load(File dataDir, String target) {
        synchronized (MetaRetryStore.class) {
            return loadLocked(dataDir, target);
        }
    }

    private static List<Entry> loadLocked(File dataDir, String target) {
        List<Entry> out = new ArrayList<>();
        Map<String, Object> root = readRoot(dataDir);
        if (root == null) return out;
        Object targetsObj = root.get("targets");
        if (!(targetsObj instanceof Map)) return out;
        Object listObj = ((Map<?, ?>) targetsObj).get(target == null ? "" : target);
        if (!(listObj instanceof List)) return out;
        for (Object o : (List<?>) listObj) {
            if (!(o instanceof Map)) continue;
            Map<?, ?> m = (Map<?, ?>) o;
            Entry e = new Entry();
            e.remotePath = str(m.get("remotePath"));
            e.target = target;
            e.localPath = str(m.get("localPath"));
            e.displayName = str(m.get("displayName"));
            e.actualLength = lng(m.get("actualLength"));
            e.actualSha256 = str(m.get("actualSha256"));
            e.localSha256 = str(m.get("localSha256"));
            e.localLength = lng(m.get("localLength"));
            e.rowId = str(m.get("rowId"));
            e.sha1 = str(m.get("sha1"));
            e.attempts = (int) Math.max(0, Math.min(1000, lng(m.get("attempts"))));
            e.nextAtMs = lng(m.get("nextAtMs"));
            e.exhausted = Boolean.TRUE.equals(m.get("exhausted"));
            String b64 = str(m.get("sidecar"));
            if (b64 != null) {
                try {
                    e.sidecar = Base64.getDecoder().decode(b64);
                } catch (IllegalArgumentException ignored) {
                    e.sidecar = null;
                }
            }
            if (e.remotePath == null || e.localPath == null) continue;
            if (out.size() < MAX_ENTRIES) out.add(e);
        }
        return out;
    }

    /** Replace this target's entries, preserving other targets. Never throws. */
    static void save(File dataDir, String target, Collection<Entry> entries) {
        synchronized (MetaRetryStore.class) {
            saveLocked(dataDir, target, entries);
        }
    }

    private static void saveLocked(File dataDir, String target, Collection<Entry> entries) {
        File f = file(dataDir);
        if (f == null) return;
        try {
            Map<String, Object> root = readRoot(dataDir);
            if (root == null) root = new LinkedHashMap<>();
            Map<String, Object> targets = new LinkedHashMap<>();
            Object existing = root.get("targets");
            if (existing instanceof Map) {
                for (Map.Entry<?, ?> en : ((Map<?, ?>) existing).entrySet()) {
                    if (en.getKey() instanceof String && en.getValue() instanceof List) {
                        targets.put((String) en.getKey(), en.getValue());
                    }
                }
            }
            List<Object> list = new ArrayList<>();
            int n = 0;
            for (Entry e : entries) {
                if (e == null || e.remotePath == null || e.localPath == null) continue;
                if (n++ >= MAX_ENTRIES) break;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("remotePath", e.remotePath);
                m.put("localPath", e.localPath);
                m.put("displayName", e.displayName == null ? "" : e.displayName);
                m.put("actualLength", e.actualLength);
                m.put("actualSha256", e.actualSha256 == null ? "" : e.actualSha256);
                if (e.localSha256 != null) {
                    m.put("localSha256", e.localSha256);
                    m.put("localLength", e.localLength);
                }
                if (e.sidecar != null) m.put("sidecar", Base64.getEncoder().encodeToString(e.sidecar));
                m.put("rowId", e.rowId == null ? "" : e.rowId);
                m.put("sha1", e.sha1 == null ? "" : e.sha1);
                m.put("attempts", e.attempts);
                m.put("nextAtMs", e.nextAtMs);
                if (e.exhausted) m.put("exhausted", true);
                list.add(m);
            }
            targets.put(target == null ? "" : target, list);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("version", 1L);
            out.put("targets", targets);
            StringBuilder sb = new StringBuilder();
            writeJson(sb, out);
            MetaSidecar.atomicWrite(f, sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Logger.w("event=meta_retry_store_failed");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readRoot(File dataDir) {
        File f = file(dataDir);
        if (f == null || !f.isFile()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[Math.min((int) Math.max(f.length(), 0), 8 * 1024 * 1024)];
            int at = 0;
            while (at < buf.length) {
                int n = in.read(buf, at, buf.length - at);
                if (n <= 0) break;
                at += n;
            }
            if (at <= 0) return null;
            Object parsed = JsonStrict.parse(new String(buf, 0, at, StandardCharsets.UTF_8));
            if (parsed instanceof Map) return (Map<String, Object>) parsed;
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String str(Object o) {
        return o instanceof String ? (String) o : null;
    }

    private static long lng(Object o) {
        if (o instanceof Number) return ((Number) o).longValue();
        if (o instanceof String) {
            try {
                return Long.parseLong(((String) o).trim());
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    @SuppressWarnings("unchecked")
    private static void writeJson(StringBuilder sb, Object o) {
        if (o == null) {
            sb.append("null");
        } else if (o instanceof String) {
            MetaJson.appendString(sb, (String) o);
        } else if (o instanceof Number || o instanceof Boolean) {
            sb.append(o.toString());
        } else if (o instanceof Map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
                if (!first) sb.append(',');
                first = false;
                MetaJson.appendString(sb, String.valueOf(e.getKey()));
                sb.append(':');
                writeJson(sb, e.getValue());
            }
            sb.append('}');
        } else if (o instanceof List) {
            sb.append('[');
            boolean first = true;
            for (Object v : (List<Object>) o) {
                if (!first) sb.append(',');
                first = false;
                writeJson(sb, v);
            }
            sb.append(']');
        } else {
            sb.append("null");
        }
    }
}
