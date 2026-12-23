package com.tongluosao.gallerysync.hook;

import android.content.Context;

import com.tongluosao.gallerysync.core.Config;
import com.tongluosao.gallerysync.core.Logger;
import com.tongluosao.gallerysync.core.MetaBackfill;
import com.tongluosao.gallerysync.core.MetaRestore;
import com.tongluosao.gallerysync.core.MetaSidecar;
import com.tongluosao.gallerysync.core.MetaV2;
import com.tongluosao.gallerysync.core.MetaV2Support;
import com.tongluosao.gallerysync.core.NetGuard;
import com.tongluosao.gallerysync.core.OriginalStore;
import com.tongluosao.gallerysync.core.UploadQueue;
import com.tongluosao.gallerysync.core.WebDavClient;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Automatic background backfill of old remote sidecars (spec 8).
 *
 * <p>Gating: meta.enabled && meta.backfill_enabled && config.isReady() && backup_enabled &&
 * WLAN (NetGuard.canUpload) && non-readonly; independent thread + own WebDAV connection, never
 * blocks upload/download queues. Event-driven by {@link GalleryHooks#selfDriveScan} plus a
 * ProgressProtocol "meta_backfill" command; per-run interval is enforced by MetaBackfill.
 */
final class MetaBackfillHook {

    private static final int MAX_MAP_ENTRIES = 20000;
    private final ClassLoader mLoader;
    private final Map<String, String> mRemotePathByLocal = new ConcurrentHashMap<>();
    private volatile Config mConfig;
    private volatile MetaBackfill mRunning;
    private volatile String mTarget;

    MetaBackfillHook(ClassLoader loader) {
        mLoader = loader;
    }

    void setConfig(Config config) {
        mConfig = config;
        String target = OriginalStore.targetKey(config);
        if (mTarget != null && !mTarget.equals(target) && mRunning != null) {
            mRunning.requestCancel();
        }
        mTarget = target;
    }

    /** Kicked from selfDriveScan: run a backfill pass when allowed (background thread). */
    void kick(String reason) {
        Config config = mConfig;
        Context context = HostContext.get(mLoader);
        if (config == null || context == null || !config.metaBackfillAllowed()) {
            return;
        }
        if (!NetGuard.canUpload(context, config.isWifiOnly())) {
            Logger.d("event=meta_backfill_skipped reason=network");
            return;
        }
        if (mRunning != null && mRunning.isRunning()) {
            return;
        }
        try {
            Map<String, MetaV2.Gallery> galleryByRel = new HashMap<>();
            Map<String, String> map = buildRemotePathMap(context, config, galleryByRel);
            File dataDir = context.getFilesDir();
            File stateFile = MetaV2Support.stateFile(dataDir);
            File tmpDir = new File(context.getCacheDir(), "remote_meta");
            WebDavClient client = new WebDavClient(config.getBaseUrl(), config.getUsername(),
                    config.getPassword());
            MetaBackfill.Settings settings = new MetaBackfill.Settings();
            settings.enabled = config.isMetaEnabled();
            settings.backfillEnabled = config.isMetaBackfillEnabled();
            settings.intervalMs = config.getMetaBackfillIntervalMs();
            settings.maxFiles = config.getMetaBackfillMaxFiles();
            settings.throttleMs = config.getMetaBackfillThrottleMs();
            settings.target = OriginalStore.targetKey(config);
            final ClassLoader loader = mLoader;
            MetaBackfill backfill = new MetaBackfill(client, config.getRemoteRoot(), stateFile,
                    tmpDir, settings, new MetaBackfill.LocalOriginals() {
                        @Override public File resolve(String rel) {
                            String local = map.get(rel);
                            if (local == null) return null;
                            File f = new File(local);
                            return f.isFile() ? f : null;
                        }

                        @Override public MetaV2.Gallery gallery(String rel) {
                            return galleryByRel.get(rel);
                        }
                    }, new MetaBackfill.Listener() {
                        @Override public void onEvent(String event, String rel, String reason) {
                            onAction(event, rel, null, reason);
                        }

                        @Override public void onAction(String event, String rel, String action,
                                String reason) {
                            String hash = MetaRestore.pathHash(rel == null ? "" : rel);
                            String line = "event=" + event + " rel_hash=" + hash + " source=backfill"
                                    + (action == null ? "" : " action=" + action)
                                    + (reason == null ? "" : " reason=" + reason);
                            if (reason == null && action == null) {
                                Logger.i(line);
                            } else {
                                Logger.w(line);
                            }
                        }
                    });
            mRunning = backfill;
            if (!backfill.triggerAsync()) {
                // triggerAsync only launches when enabled/interval ok; a disabled run is skipped
                client.close();
                return;
            }
            Logger.i("event=meta_backfill_started reason=" + reason + " target_hash="
                    + MetaRestore.pathHash(OriginalStore.targetKey(config)));
        } catch (Throwable t) {
            Logger.w("event=meta_backfill_failed reason=" + t.getClass().getSimpleName());
        }
    }

    void cancel() {
        MetaBackfill running = mRunning;
        if (running != null) running.requestCancel();
    }

    /**
     * rel -> local original path. OriginalStore records first (remotePath -> originalLocalPath),
     * then the current gallery backup scan (localFlag 7/8 rows) mapped through the upload layout.
     */
    private Map<String, String> buildRemotePathMap(Context context, Config config,
            Map<String, MetaV2.Gallery> galleryByRel) {
        Map<String, String> map = new HashMap<>();
        try {
            OriginalStore store = OriginalStore.get(context);
            List<OriginalStore.Record> records = store.recordsForTarget(config);
            for (OriginalStore.Record record : records) {
                if (record == null || record.remotePath == null || record.originalLocalPath == null) {
                    continue;
                }
                String rel = relOf(config, record.remotePath);
                if (rel == null || isHidden(rel)) continue;
                map.put(rel, record.originalLocalPath);
            }
        } catch (Throwable t) {
            Logger.d("event=meta_backfill_registry_failed reason=" + t.getClass().getSimpleName());
        }
        try {
            List<CloudItemReader.Item> items = BackupSelfDrive.scan(context, config);
            for (CloudItemReader.Item item : items) {
                if (item == null || item.path == null) continue;
                if (item.path.contains(".gallerysync-slim")) continue;
                String remote = UploadQueue.remotePathFor(config, item.path, item.video, item.date);
                String rel = relOf(config, remote);
                if (rel == null || isHidden(rel)) continue;
                if (item.gallery != null && galleryByRel.size() < MAX_MAP_ENTRIES) {
                    // Gallery evidence is kept for every rel (even when a registry path wins),
                    // so v1 upgrades / missing sidecars / pending writes all carry album fields (F13).
                    galleryByRel.put(rel, item.gallery);
                }
                String existing = map.get(rel);
                if (existing == null && map.size() < MAX_MAP_ENTRIES) {
                    map.put(rel, item.path);
                }
            }
        } catch (Throwable t) {
            Logger.d("event=meta_backfill_scan_failed reason=" + t.getClass().getSimpleName());
        }
        return map;
    }

    private static String relOf(Config config, String remotePath) {
        if (remotePath == null || remotePath.isEmpty()) return null;
        String rel = com.tongluosao.gallerysync.core.RemoteHashes.relativeOf(config.getRemoteRoot(),
                remotePath);
        if (rel == null) return null;
        if (rel.startsWith("/")) rel = rel.substring(1);
        if (rel.isEmpty()) return null;
        return rel;
    }

    private static boolean isHidden(String rel) {
        return MetaSidecar.isHiddenRel(rel);
    }
}
