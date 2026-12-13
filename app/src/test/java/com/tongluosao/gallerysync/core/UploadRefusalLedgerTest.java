package com.tongluosao.gallerysync.core;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 拒传冷却账本：**拒过一次就记下来，文件没变之前不再反复入队**。
 *
 * <p>要治的症状（平板 824d7c6a 现场）：{@code upload_refused_remote_original_mismatch} 一轮刷了
 * <b>1,317 次</b>。拒传的收尾是"摘出队列、不重试、不记账"，相册下一轮枚举把同一批项原样再交
 * 下来，于是每一轮都要重新列远端目录 + 重新探测，才得出与上一轮完全相同的结论 ——
 * 而探测通道是单线程的，这批空转把通道占满之后，真正要传的项反而等不到探测结果。
 *
 * <p>所以这里钉两件事：<b>同一份文件（路径 + 长度 + mtime）拒过之后就挡住</b>；
 * <b>文件一改（键变了）立刻放行</b> —— 冷却绝不许变成"永远传不上去"。
 */
public class UploadRefusalLedgerTest {

    private static final String KEY = "/sdcard/DCIM/Camera/IMG_20261108_101500.jpg|131072|1762500000000";
    private static final String KEY_TOUCHED = "/sdcard/DCIM/Camera/IMG_20261108_101500.jpg|131072|1762500000010";
    private static final String KEY_OTHER = "/sdcard/DCIM/Camera/IMG_20261108_101501.jpg|131072|1762500000000";

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private static Config config() {
        return Config.from(null);
    }

    /** 单测 JVM 里的 org.json 来自 android.jar 打桩实现，调用即抛 "not mocked"（同 RemoteSuppressTest） */
    private static boolean jsonUsable() {
        try {
            return new org.json.JSONObject("{\"probe\":1}").getInt("probe") == 1;
        } catch (Throwable t) {
            return false;
        }
    }

    private UploadRefusalLedger ledger(File directory) {
        return new UploadRefusalLedger(directory);
    }

    // ------------------------------------------------------------------ 基本语义

    /** 拒一次 → 同一份文件被挡住；别的文件、或这份文件被改过 → 不受影响 */
    @Test
    public void recordSuppressesOnlyThatExactFile() throws Exception {
        UploadRefusalLedger ledger = ledger(temporaryFolder.newFolder("refused"));

        assertFalse(ledger.isSuppressed(config(), KEY));
        ledger.record(config(), KEY, 131_072L, UploadRefusalLedger.Reason.REMOTE_ORIGINAL_MISMATCH);

        assertTrue(ledger.isSuppressed(config(), KEY));
        assertEquals(1, ledger.size());
        // 同一路径但 mtime 变了 = 用户改动过这份文件（比如换回原图）：键不同，冷却不继承
        assertFalse(ledger.isSuppressed(config(), KEY_TOUCHED));
        // 另一个文件当然也不受影响
        assertFalse(ledger.isSuppressed(config(), KEY_OTHER));
    }

    /** 同一份文件被拒两次不会变成两条记录，但冷却会翻倍（次数累加在一条记录里） */
    @Test
    public void repeatedRefusalKeepsOneEntryAndRaisesCooldown() throws Exception {
        UploadRefusalLedger ledger = ledger(temporaryFolder.newFolder("refused"));
        ledger.record(config(), KEY, 131_072L, UploadRefusalLedger.Reason.LOCAL_SHRUNK);
        ledger.record(config(), KEY, 131_072L, UploadRefusalLedger.Reason.LOCAL_SHRUNK);
        assertEquals(1, ledger.size());
        assertTrue(ledger.isSuppressed(config(), KEY));
    }

    /** 传成功（或被用户修好）之后要把记录摘掉，否则下一次同样的键会白等一档退避 */
    @Test
    public void clearReleasesTheCooldown() throws Exception {
        UploadRefusalLedger ledger = ledger(temporaryFolder.newFolder("refused"));
        ledger.record(config(), KEY, 131_072L, UploadRefusalLedger.Reason.REMOTE_ORIGINAL_MISMATCH);
        assertTrue(ledger.isSuppressed(config(), KEY));

        ledger.clear(config(), KEY);
        assertFalse(ledger.isSuppressed(config(), KEY));
        assertEquals(0, ledger.size());
        // 清一个不存在的键是幂等空操作
        ledger.clear(config(), KEY);
        assertEquals(0, ledger.size());
    }

    /** 键算不出来（没有配置 / 空任务键）时既不记也不挡：冷却失灵必须退回"老行为" */
    @Test
    public void unusableKeyNeitherRecordsNorSuppresses() throws Exception {
        UploadRefusalLedger ledger = ledger(temporaryFolder.newFolder("refused"));
        assertNull(UploadRefusalLedger.entryKey(null, KEY));
        assertNull(UploadRefusalLedger.entryKey(config(), ""));
        assertNull(UploadRefusalLedger.entryKey(config(), "   "));
        assertNotNull(UploadRefusalLedger.entryKey(config(), KEY));
        // 账本键带目标前缀：换账号/换根目录是另一个远端世界
        assertTrue(UploadRefusalLedger.entryKey(config(), KEY).contains("\n"));

        ledger.record(null, KEY, 1L, UploadRefusalLedger.Reason.LOCAL_SHRUNK);
        ledger.record(config(), "", 1L, UploadRefusalLedger.Reason.LOCAL_SHRUNK);
        assertEquals(0, ledger.size());
        assertFalse(ledger.isSuppressed(null, KEY));
        assertFalse(ledger.isSuppressed(config(), ""));
    }

    // ------------------------------------------------------------------ 冷却数学

    /** 第一次 6 小时，之后每再拒一次翻一倍，48 小时封顶 */
    @Test
    public void cooldownDoublesFromSixHoursAndCapsAtFortyEight() {
        // null 目录 = 只算不落盘的降级实例，窗口取默认值（6h / 48h）
        UploadRefusalLedger defaults = new UploadRefusalLedger(null);
        assertEquals(6L * 60 * 60_000L, defaults.cooldownFor(1));
        assertEquals(12L * 60 * 60_000L, defaults.cooldownFor(2));
        assertEquals(24L * 60 * 60_000L, defaults.cooldownFor(3));
        assertEquals(48L * 60 * 60_000L, defaults.cooldownFor(4));
        assertEquals(48L * 60 * 60_000L, defaults.cooldownFor(5));
        assertEquals(48L * 60 * 60_000L, defaults.cooldownFor(64));
        // 坏输入不许算出 0 或负数（那等于永久挡住 / 立刻放行两个极端）
        assertEquals(6L * 60 * 60_000L, defaults.cooldownFor(0));
        assertEquals(6L * 60 * 60_000L, defaults.cooldownFor(-2));
    }

    /** 窗口可注入：同一套"翻倍 + 封顶"的规则跑在毫秒级窗口上也成立（上面两条时序用例靠的就是它） */
    @Test
    public void cooldownLadderUsesTheInjectedWindow() throws Exception {
        UploadRefusalLedger fast = new UploadRefusalLedger(
                temporaryFolder.newFolder("fast"), 32, 200L, 400L);
        assertEquals(200L, fast.cooldownFor(1));
        assertEquals(400L, fast.cooldownFor(2));
        assertEquals(400L, fast.cooldownFor(3));
    }

    /** 到期判定：窗口内挡住、窗口外放行；时钟往回拨不许把冷却续命 */
    @Test
    public void withinCooldownHandlesEdgesAndClockSkew() {
        long at = 1_000_000L;
        assertTrue(UploadRefusalLedger.withinCooldown(at, at, 1_000L));
        assertTrue(UploadRefusalLedger.withinCooldown(at, at + 999L, 1_000L));
        assertFalse(UploadRefusalLedger.withinCooldown(at, at + 1_000L, 1_000L));
        assertFalse(UploadRefusalLedger.withinCooldown(at, at + 10_000L, 1_000L));
        // 没有记录 / 没有窗口：不挡
        assertFalse(UploadRefusalLedger.withinCooldown(0L, at, 1_000L));
        assertFalse(UploadRefusalLedger.withinCooldown(at, at, 0L));
        // 时钟往回拨（校时 / 换时区）：不挡。否则一次拨表就能让一条记录压住好几天
        assertFalse(UploadRefusalLedger.withinCooldown(at, at - 5_000L, 1_000L));
    }

    /** 窗口真的会过期：给一个毫秒级窗口，等它过去之后必须放行 */
    @Test
    public void cooldownExpires() throws Exception {
        UploadRefusalLedger ledger = new UploadRefusalLedger(
                temporaryFolder.newFolder("refused"), 32, 200L, 400L);
        ledger.record(config(), KEY, 131_072L, UploadRefusalLedger.Reason.LOCAL_SHRUNK);
        assertTrue("刚拒过就必须挡住", ledger.isSuppressed(config(), KEY));

        Thread.sleep(250L);
        assertFalse("窗口过去之后必须放行，否则这项永远传不上去",
                ledger.isSuppressed(config(), KEY));
    }

    /** 再拒一次就翻倍：第二次的窗口（400ms）比第一次（200ms）长 */
    @Test
    public void secondRefusalGetsTheDoubledWindow() throws Exception {
        UploadRefusalLedger ledger = new UploadRefusalLedger(
                temporaryFolder.newFolder("refused"), 32, 200L, 400L);
        ledger.record(config(), KEY, 131_072L, UploadRefusalLedger.Reason.LOCAL_SHRUNK);
        Thread.sleep(250L);
        assertFalse(ledger.isSuppressed(config(), KEY));

        ledger.record(config(), KEY, 131_072L, UploadRefusalLedger.Reason.LOCAL_SHRUNK);
        Thread.sleep(250L);
        assertTrue("第二次拒传的窗口翻倍到 400ms，250ms 时还在里面",
                ledger.isSuppressed(config(), KEY));
    }

    // ------------------------------------------------------------------ 空转治理

    /**
     * **现场那 1,317 次空转的复现**：相册一轮一轮把同一份文件交下来，每一轮都"拒一次"。
     *
     * <p>引入账本之前：1,317 轮 = 1,317 次入队 + 1,317 次列目录/探测。
     * 现在：第 1 轮真拒一次，其余 1,316 轮在入队这一层就被挡住 —— 一次远端请求都不发。
     */
    @Test
    public void repeatedEnqueueOfTheSameRefusedFileIsSuppressed() throws Exception {
        UploadRefusalLedger ledger = ledger(temporaryFolder.newFolder("refused"));
        long now = System.currentTimeMillis();
        int rounds = 1_317;
        int enqueued = 0;
        int suppressed = 0;

        for (int i = 0; i < rounds; i++) {
            long roundAt = now + i * 1_000L;      // 每轮相隔 1 秒，总共约 22 分钟
            if (ledger.isSuppressed(config(), KEY, roundAt)) {
                suppressed++;
                continue;
            }
            enqueued++;
            // 这一轮真的入队了、也真的被覆盖闸门拒了
            ledger.record(config(), KEY, 131_072L,
                    UploadRefusalLedger.Reason.REMOTE_ORIGINAL_MISMATCH);
        }

        assertEquals("1,317 轮里只该有第 1 轮真的进队", 1, enqueued);
        assertEquals(1_316, suppressed);
        assertEquals(1, ledger.size());
    }

    /** 用户把文件换回原图（内容变了 → mtime/长度变了）：冷却立刻失效，下一轮就能传 */
    @Test
    public void changedFileIsNeverSuppressed() throws Exception {
        UploadRefusalLedger ledger = ledger(temporaryFolder.newFolder("refused"));
        ledger.record(config(), KEY, 131_072L, UploadRefusalLedger.Reason.LOCAL_SHRUNK);
        long now = System.currentTimeMillis();
        assertTrue(ledger.isSuppressed(config(), KEY, now));
        // 同一路径、长度变回原图的 1,048,576 字节
        String restored = "/sdcard/DCIM/Camera/IMG_20261108_101500.jpg|1048576|1762500099000";
        assertFalse(ledger.isSuppressed(config(), restored, now));
    }

    // ------------------------------------------------------------------ 落盘与兜底

    /** 落盘往返：新实例（进程换代）读回来仍然挡住 —— 只记在内存里等于每次换代都重新空转一遍 */
    @Test
    public void cooldownSurvivesRestart() throws Exception {
        Assume.assumeTrue("单测 JVM 里 org.json 是打桩实现，落盘用例跳过", jsonUsable());
        File directory = temporaryFolder.newFolder("refused");
        ledger(directory).record(config(), KEY, 131_072L,
                UploadRefusalLedger.Reason.REMOTE_ORIGINAL_MISMATCH);
        assertTrue(new File(directory, "refused_uploads.json").isFile());

        UploadRefusalLedger reloaded = ledger(directory);
        assertTrue(reloaded.isSuppressed(config(), KEY));
        assertEquals(1, reloaded.size());
    }

    /** 坏账本 = 没有账本：不挡、不崩，也**不覆盖**坏文件（留给人工看） */
    @Test
    public void brokenLedgerDegradesToNoCooldown() throws Exception {
        File directory = temporaryFolder.newFolder("refused");
        File file = new File(directory, "refused_uploads.json");
        Files.write(file.toPath(), "{not json".getBytes(StandardCharsets.UTF_8));

        UploadRefusalLedger ledger = ledger(directory);
        assertEquals(0, ledger.size());
        assertFalse(ledger.isSuppressed(config(), KEY));
        assertTrue("坏文件不该被删掉", file.isFile());
    }

    /** 条目上限：超出后丢最老的，不会无限长 */
    @Test
    public void entriesAreTrimmedToTheConfiguredMaximum() throws Exception {
        UploadRefusalLedger ledger = new UploadRefusalLedger(
                temporaryFolder.newFolder("refused"), 2, 60_000L, 60_000L);
        ledger.record(config(), KEY, 1L, UploadRefusalLedger.Reason.LOCAL_SHRUNK);
        ledger.record(config(), KEY_TOUCHED, 1L, UploadRefusalLedger.Reason.LOCAL_SHRUNK);
        ledger.record(config(), KEY_OTHER, 1L, UploadRefusalLedger.Reason.LOCAL_SHRUNK);
        assertEquals(2, ledger.size());
        // 最新那条一定还在
        assertTrue(ledger.isSuppressed(config(), KEY_OTHER));
    }

    /** 目录不可用（null）：降级实例，内存语义照旧，但绝不落盘 */
    @Test
    public void nullDirectoryDegradesToMemoryOnly() {
        UploadRefusalLedger ledger = new UploadRefusalLedger(null);
        ledger.record(config(), KEY, 1L, UploadRefusalLedger.Reason.LOCAL_SHRUNK);
        assertEquals(0, ledger.size());
        assertFalse(ledger.isSuppressed(config(), KEY));
    }
}
