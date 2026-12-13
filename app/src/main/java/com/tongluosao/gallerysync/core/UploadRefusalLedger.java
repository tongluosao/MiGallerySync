package com.tongluosao.gallerysync.core;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 「这一份文件刚刚被覆盖闸门拒过一次」的账本 —— 拒传之后的**长冷却**。
 *
 * <p>要解决的问题（平板 824d7c6a 现场）：{@code event=upload_refused_remote_original_mismatch}
 * 在一段时间里刷了 <b>1,317 次</b>，而它对应的动作是"什么都不做"：拒传的分支按"跳过"收尾
 * （{@code mPending.remove} + 不重试 + 不记 done）。相册下一轮枚举会把同一批脏项原样再交下来，
 * 于是这一项重新入队 → 重新列远端目录 / 重新探测 → 再次拒传。每一圈都要吃掉探测通道上的一次
 * 往返，而探测通道是**单线程**的（{@link UploadQueue#PROBE_POOL}）：被这种空转占满之后，
 * 真正要传的项就会等不到探测结果 —— 那正是 {@code upload_probe_deadline} 的另一条诱因。
 *
 * <p>所以拒传必须留下痕迹，而且**要落盘**：相册进程会被热重载换代、也会被杀掉重启，只记在
 * 内存里等于每次换代都重新空转一遍。键与 {@link UploadQueue} 的任务键一致（{@code 路径+大小+mtime}），
 * 含义是"**这一份**文件（长度与修改时间都没变）刚被拒过"：
 * <ul>
 *   <li>文件被改动（哪怕只是 mtime 变了）→ 换了一个键，冷却不继承，立刻允许再试；</li>
 *   <li>重复拒传不会把冷却一直续命：每再拒一次翻一倍（{@link #COOLDOWN_MS} 起，
 *       {@link #COOLDOWN_MAX_MS} 封顶），于是同一项最多每天碰几次，而不是每小时几百次；</li>
 *   <li>账本与 {@link OriginalStore} / {@link RemoteSuppress} 同目录、同 JSON 写法、同样按
 *       目标（主机 + 账号 + 远端根）分区：换账号/换根目录是另一个远端世界，旧账本不该生效。</li>
 * </ul>
 *
 * <p>账本读不出来（坏文件、写盘失败）时一律<b>当作没有冷却</b>并停止写入：账本坏了顶多回到
 * "每轮都拒一次"的旧行为，绝不能让上传链路因为账本崩掉。
 */
public final class UploadRefusalLedger {

    private static final String DIR = "webdav_sync";
    private static final String FILE_NAME = "refused_uploads.json";
    private static final String KEY_VERSION = "version";
    private static final String KEY_ENTRIES = "entries";
    private static final String KEY_KEY = "k";
    private static final String KEY_AT = "at";
    private static final String KEY_REMOTE_LEN = "rl";
    private static final String KEY_REASON = "r";
    private static final String KEY_STRIKES = "n";

    /** 第一次拒传之后的冷却：6 小时。 */
    static final long COOLDOWN_MS = 6 * 60 * 60_000L;
    /** 冷却的上限：同一份文件反复被拒，最多也只放到 2 天一次。 */
    static final long COOLDOWN_MAX_MS = 48 * 60 * 60_000L;
    /** 一条记录最多留多久：超过就整条丢掉（下次命中重新从 6 小时起算）。 */
    static final long ENTRY_TTL_MS = 7L * 24 * 60 * 60_000L;
    /** 账本条目上限：超出后丢最老的。正常用户远达不到这个量级。 */
    static final int MAX_ENTRIES = 20_000;

    private static volatile UploadRefusalLedger sInstance;

    /** 拒传原因。写进账本只为排障，**不参与判定**（判定只看时间与次数）。 */
    enum Reason {
        /** 远端同名对象的长度与本地不同，且本地这份不是登记过的那条原图 */
        REMOTE_ORIGINAL_MISMATCH("remote_original_mismatch"),
        /** 本地这份比远端（或注册表登记的）原图小 —— 瘦身图不许覆盖原图 */
        LOCAL_SHRUNK("local_shrunk");

        private final String mWire;

        Reason(String wire) {
            mWire = wire;
        }

        String wire() {
            return mWire;
        }

        static Reason fromWire(String raw) {
            if (raw != null) {
                for (Reason reason : values()) {
                    if (reason.mWire.equalsIgnoreCase(raw.trim())) {
                        return reason;
                    }
                }
            }
            return REMOTE_ORIGINAL_MISMATCH;
        }
    }

    private final Object mLock = new Object();
    /** null 表示降级实例（账本不可用）：只做内存判断，永不落盘 */
    private final File mFile;
    private final String mFileName;
    private final int mMaxEntries;
    private final long mCooldownMs;
    private final long mCooldownMaxMs;
    /** 键 = 目标 + "\n" + 任务键（路径|大小|mtime） */
    private final LinkedHashMap<String, Entry> mEntries = new LinkedHashMap<>();
    private boolean mHealthy = true;
    /** 写盘失败过一次：本次进程内不再尝试落盘，只保留内存账本 */
    private boolean mWriteBlocked;

    /** 一条冷却记录：什么时候拒的、拒了几次、当时远端多大、为什么。 */
    private static final class Entry {
        final long at;
        final int strikes;
        final long remoteLength;
        final Reason reason;

        Entry(long at, int strikes, long remoteLength, Reason reason) {
            this.at = at;
            this.strikes = strikes;
            this.remoteLength = remoteLength;
            this.reason = reason;
        }
    }

    private UploadRefusalLedger(Context context) {
        this(new File(context.getApplicationContext().getFilesDir(), DIR),
                MAX_ENTRIES, COOLDOWN_MS, COOLDOWN_MAX_MS);
    }

    UploadRefusalLedger(File directory) {
        this(directory, MAX_ENTRIES, COOLDOWN_MS, COOLDOWN_MAX_MS);
    }

    /** 上限与冷却可调，便于单测用秒级窗口验证到期与翻倍行为。 */
    UploadRefusalLedger(File directory, int maxEntries, long cooldownMs, long cooldownMaxMs) {
        mMaxEntries = Math.max(maxEntries, 1);
        mCooldownMs = Math.max(cooldownMs, 1L);
        mCooldownMaxMs = Math.max(cooldownMaxMs, mCooldownMs);
        mFileName = FILE_NAME;
        if (directory == null) {
            mFile = null;
            mHealthy = false;
            return;
        }
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            Logger.w("event=upload_refusal_dir_failed dir=" + directory);
            mFile = null;
            mHealthy = false;
            return;
        }
        mFile = new File(directory, FILE_NAME);
        load();
    }

    /** 降级实例：进程里用，不落盘。 */
    private UploadRefusalLedger() {
        mFile = null;
        mFileName = FILE_NAME;
        mMaxEntries = MAX_ENTRIES;
        mCooldownMs = COOLDOWN_MS;
        mCooldownMaxMs = COOLDOWN_MAX_MS;
        mHealthy = false;
    }

    public static UploadRefusalLedger get(Context context) {
        UploadRefusalLedger instance = sInstance;
        if (instance != null) {
            return instance;
        }
        synchronized (UploadRefusalLedger.class) {
            if (sInstance == null) {
                try {
                    sInstance = new UploadRefusalLedger(context);
                } catch (Throwable t) {
                    Logger.w("event=upload_refusal_init_failed reason=" + t);
                    sInstance = new UploadRefusalLedger();
                }
            }
            return sInstance;
        }
    }

    /**
     * 拒传之后该等多久才允许同一份文件再试一次。
     *
     * <p>按"这是第几次拒"逐级翻倍（6h → 12h → 24h → 48h 封顶）。为什么不固定 6 小时：
     * 固定值等于"每天同样的 4 次空转"，而有些项（例如本地只剩一张低清图、远端原图完好的照片）
     * 永远会被拒 —— 那 4 次也全是白费。翻倍之后同类项很快退到两天一次，代价可以忽略，
     * 而**真被用户修好的项**（换回原图、删掉远端那份）最多两天内就会被重新试到。
     */
    long cooldownFor(int strikes) {
        int shift = Math.min(Math.max(strikes - 1, 0), 4);
        // 位移前先挡溢出：strikes 来自落盘文件，坏数据不该让窗口算出负数
        long scaled = mCooldownMs <= (Long.MAX_VALUE >> shift)
                ? (mCooldownMs << shift)
                : Long.MAX_VALUE;
        return Math.min(scaled, mCooldownMaxMs);
    }

    /**
     * 纯判定：{@code refusedAt} 那一刻拒传的记录，在 {@code now} 还能不能挡住同一份文件。
     *
     * <p>时钟往回跳过（校时、换时区）时**不挡**：否则一次拨表就能让一条记录压住好几天。
     */
    static boolean withinCooldown(long refusedAt, long now, long cooldownMs) {
        if (refusedAt <= 0L || cooldownMs <= 0L) {
            return false;
        }
        long elapsed = now - refusedAt;
        if (elapsed < 0L) {
            return false;
        }
        return elapsed < cooldownMs;
    }

    /**
     * 这一份文件是不是还在拒传冷却里。
     *
     * <p>算不出键（没有配置 / 空任务键）、账本读不出来，一律返回 false：冷却失灵时的行为必须与
     * 引入账本之前完全一致（最多多拒几次，不会少传一个文件）。
     */
    public boolean isSuppressed(Config config, String taskKey) {
        return isSuppressed(config, taskKey, System.currentTimeMillis());
    }

    boolean isSuppressed(Config config, String taskKey, long now) {
        String key = entryKey(config, taskKey);
        if (key == null) {
            return false;
        }
        synchronized (mLock) {
            Entry entry = mEntries.get(key);
            if (entry == null) {
                return false;
            }
            if (now - entry.at >= ENTRY_TTL_MS) {
                // 太老的记录连"拒过几次"都不该再算账：整条丢掉，下次重新从 6 小时起算
                mEntries.remove(key);
                return false;
            }
            return withinCooldown(entry.at, now, cooldownFor(entry.strikes));
        }
    }

    /**
     * 记一次拒传：同一份文件（键相同）在冷却期内不再被相册枚举反复入队。
     *
     * <p>幂等：同一轮里几个 worker 同时拒同一项时只写一次盘；重复拒传只累加次数、
     * 刷新时间戳（冷却因此逐级拉长）。
     */
    public void record(Config config, String taskKey, long remoteLength, Reason reason) {
        String key = entryKey(config, taskKey);
        if (key == null) {
            return;
        }
        synchronized (mLock) {
            if (!mHealthy) {
                Logger.w("event=upload_refusal_write_skipped key=" + taskKey
                        + " reason=ledger_unavailable");
                return;
            }
            Entry previous = mEntries.get(key);
            int strikes = (previous == null ? 0 : previous.strikes) + 1;
            mEntries.put(key, new Entry(System.currentTimeMillis(), strikes, remoteLength,
                    reason == null ? Reason.REMOTE_ORIGINAL_MISMATCH : reason));
            trimLocked();
            if (mWriteBlocked) {
                Logger.d("event=upload_refusal_memory_only entries=" + mEntries.size());
                return;
            }
            try {
                saveLocked();
                Logger.i("event=upload_refusal_recorded key=" + taskKey
                        + " strikes=" + strikes
                        + " cooldown_ms=" + cooldownFor(strikes)
                        + " remote_len=" + remoteLength
                        + " reason=" + (reason == null ? Reason.REMOTE_ORIGINAL_MISMATCH : reason).wire()
                        + " entries=" + mEntries.size());
            } catch (Throwable t) {
                // 写不进去（磁盘满、文件坏了）就降级成"只在本次进程里生效"：不回滚这次记录，
                // 也不让上传链路跟着失败
                mWriteBlocked = true;
                Logger.e("event=upload_refusal_save_failed key=" + taskKey, t);
            }
        }
    }

    /**
     * 这一项后来传上去了（或被用户修好）：把冷却记录摘掉。
     *
     * <p>只在真的有条目时才写盘 —— 传成功是热路径，绝大多数项根本没有记录。
     */
    public void clear(Config config, String taskKey) {
        String key = entryKey(config, taskKey);
        if (key == null) {
            return;
        }
        synchronized (mLock) {
            if (mEntries.remove(key) == null || !mHealthy || mWriteBlocked) {
                return;
            }
            try {
                saveLocked();
            } catch (Throwable t) {
                mWriteBlocked = true;
                Logger.e("event=upload_refusal_save_failed key=" + taskKey, t);
            }
        }
    }

    /** 账本条目条数（测试与排障用）。 */
    int size() {
        synchronized (mLock) {
            return mEntries.size();
        }
    }

    int maxEntries() {
        return mMaxEntries;
    }

    /** 账本键：目标 + 任务键；参数不足时返回 null（表示"不记也不问"）。 */
    static String entryKey(Config config, String taskKey) {
        if (config == null) {
            return null;
        }
        String key = taskKey == null ? "" : taskKey.trim();
        if (key.isEmpty()) {
            return null;
        }
        String target = OriginalStore.targetKey(config);
        if (target.isEmpty()) {
            return null;
        }
        return target + "\n" + key;
    }

    private void trimLocked() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Entry>> iterator = mEntries.entrySet().iterator();
        while (iterator.hasNext()) {
            Entry entry = iterator.next().getValue();
            if (entry == null || now - entry.at >= ENTRY_TTL_MS) {
                iterator.remove();
            }
        }
        iterator = mEntries.entrySet().iterator();
        while (mEntries.size() > mMaxEntries && iterator.hasNext()) {
            iterator.next();
            iterator.remove();
        }
    }

    private void saveLocked() throws IOException {
        try {
            JSONObject root = new JSONObject();
            root.put(KEY_VERSION, 1);
            JSONArray entries = new JSONArray();
            for (Map.Entry<String, Entry> item : mEntries.entrySet()) {
                Entry entry = item.getValue();
                if (entry == null) {
                    continue;
                }
                JSONObject one = new JSONObject();
                one.put(KEY_KEY, item.getKey());
                one.put(KEY_AT, entry.at);
                one.put(KEY_REMOTE_LEN, entry.remoteLength);
                one.put(KEY_REASON, entry.reason.wire());
                one.put(KEY_STRIKES, entry.strikes);
                entries.put(one);
            }
            root.put(KEY_ENTRIES, entries);
            OriginalStore.writeJsonAtomically(mFile, mFileName, root);
        } catch (JSONException invalid) {
            throw new IOException("cannot encode upload refusal ledger", invalid);
        }
    }

    private void load() {
        if (mFile == null || !mFile.exists()) {
            return;
        }
        try {
            JSONObject root = OriginalStore.readJsonFile(mFile);
            JSONArray entries = root.optJSONArray(KEY_ENTRIES);
            if (entries == null) {
                throw new IOException("invalid upload refusal ledger entry list");
            }
            for (int i = 0; i < entries.length(); i++) {
                JSONObject item = entries.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                String key = item.optString(KEY_KEY, "").trim();
                if (key.isEmpty()) {
                    continue;
                }
                if (!mEntries.containsKey(key)) {
                    mEntries.put(key, new Entry(item.optLong(KEY_AT, 0L),
                            Math.max(item.optInt(KEY_STRIKES, 1), 1),
                            item.optLong(KEY_REMOTE_LEN, 0L),
                            Reason.fromWire(item.optString(KEY_REASON, ""))));
                }
            }
            trimLocked();
        } catch (Throwable t) {
            // 坏账本 = 没有账本：文件不动（留给人工查看），本次运行不冷却、也不覆盖它
            mHealthy = false;
            mEntries.clear();
            Logger.e("event=upload_refusal_load_failed file=" + mFile, t);
        }
    }
}
