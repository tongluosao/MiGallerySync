package com.tongluosao.gallerysync.core;

/**
 * 探测通道（{@code PROBE_POOL}）的并发、排队与冷却策略。**纯函数**，全部可单测。
 *
 * <p>为什么要把这些数字从 {@code UploadQueue} 里搬出来（真机 2026-12，平板 824d7c6a）：
 * 修复前探测执行器是"1 线程 + 队列 1 格 + AbortPolicy"。一条在巨大目录上的慢 PROPFIND
 * 会把唯一那条线程占住（{@code WebDavTimeoutPolicy} 给元数据请求的读超时是 90 秒、还会
 * 换连接重试一次，也就是最坏 180 秒），而这期间每一路 worker 的探测都被
 * {@code AbortPolicy} 立刻拒掉：一次现场日志里 1,124 次 {@code upload_probe_rejected}，
 * 每一次都是一条"零字节 fail-closed 再退避 30 秒"的项 —— 队列看起来在动，其实只是在
 * 原地撞墙。这里的策略回答三个问题：
 *
 * <ol>
 *   <li><b>开几路、排多长</b>（{@link #PROBE_THREADS} / {@link #PROBE_QUEUE_CAPACITY}）：
 *       探测是纯等待，两路就能把"第一条慢、后面全废"变成"另一条先答"；队列给足余量，
 *       真正的闸门是下面的硬截止，而不是"满了就拒"。</li>
 *   <li><b>通道饱和时 worker 该等多久</b>（{@link #channelBusyDelayMs}）：**绝不 0ms 重试**。
 *       这一点是本次修复的核心：0ms 拒单会让所有 worker 同时回到队首，用毫秒级的速度
 *       把上千条任务轮流撞一遍，既刷不出进度又白烧 CPU 与日志。</li>
 *   <li><b>探测连接自己的读超时</b>（{@link #probeReadTimeoutMs}）：从元数据请求那个固定的
 *       90 秒压到"硬截止 + 2 秒"，这样一条慢 PROPFIND 最多占住一条池线程约十秒 ——
 *       而不是 90 秒（还会换连接再试一次，最坏 180 秒）。{@code Future.cancel(true)}
 *       打断不了阻塞中的 socket 读，所以**只有压读超时才能真正把线程还回池里**
 *       （这正是"单线程池被一条请求永久卡死"的物理原因）。</li>
 * </ol>
 */
public final class ProbeChannelPolicy {

    private ProbeChannelPolicy() {
    }

    /**
     * 探测执行器的线程数。
     *
     * <p>两路：一条慢 PROPFIND 占着也还有一条能答；再多就只是在和上传抢同一份上行
     * （探测本身只是几十字节的元数据请求，不需要更多）。
     */
    public static final int PROBE_THREADS = 2;

    /**
     * 探测执行器的排队上限。
     *
     * <p>排队本身不再是"拖死上传链路"的原因：worker 只等到硬截止就把这一项按 fail-closed
     * 放回队列（零字节），排队中的探测随后自己跑完，结果照常进目录缓存给后面几十项用。
     * 所以这里宁可有界地排一会儿，也不要"满了就拒"—— 拒绝的代价是这一项白等一整档退避，
     * 而排队的代价只是复用同一份名单稍晚一点。
     */
    public static final int PROBE_QUEUE_CAPACITY = 8;

    /**
     * 通道冷却的起始时长（毫秒）。
     *
     * <p>3.5 秒：既够一条正常的 PROPFIND 跑完（几十到几百毫秒），又不至于让 worker 干等。
     * 取 3 秒以下会让"通道刚恢复"和"还在饱和"这两种情况难以区分，取 5 秒以上则会让
     * 队列在通道恢复之后白白静默。
     */
    public static final long CHANNEL_COOLDOWN_BASE_MS = 3_500L;

    /** 通道冷却的上限：真机实测里，越过 5 秒还没有任何一路探测成功，基本就是远端元数据面挂了 */
    public static final long CHANNEL_COOLDOWN_MAX_MS = 5_000L;

    /**
     * 连续几次"探测没答上来"就判定通道饱和、让整队进入冷却。
     *
     * <p>取 3：一两项超时可能只是某一项自己在巨大目录上撞上了冷对象（真机 6.8 秒那种），
     * 连着三项都答不上来才说明是通道的问题 —— 那就不该让每一路继续各自撞，而是整队歇一下。
     */
    public static final int FAIL_CLOSED_STREAK_FOR_COOLDOWN = 3;

    /** 通道冷却里给同一个目录之外的项加的抖动上限：避免所有 worker 在同一毫秒一起醒来再撞一次 */
    public static final long CHANNEL_JITTER_MAX_MS = 1_499L;

    /** 探测连接的读超时比硬截止多留的余量：让"池线程自己超时"总是发生在"worker 放弃"之前 */
    public static final long PROBE_READ_MARGIN_MS = 2_000L;

    /** 探测连接读超时的下限：再小的值会让正常的冷对象 PROPFIND 被误杀 */
    public static final long PROBE_READ_TIMEOUT_MIN_MS = 1_000L;

    /**
     * 第 {@code streak} 档通道冷却时长：{@link #CHANNEL_COOLDOWN_BASE_MS} 起，逐档翻倍，
     * 封顶 {@link #CHANNEL_COOLDOWN_MAX_MS}。{@code streak <= 0} 表示通道不在冷却里，返回 0。
     */
    public static long channelCooldownMs(int streak) {
        if (streak <= 0) {
            return 0L;
        }
        int shift = Math.min(streak - 1, 6);
        long ms = CHANNEL_COOLDOWN_BASE_MS << shift;
        return Math.min(ms, CHANNEL_COOLDOWN_MAX_MS);
    }

    /** 通道冷却到什么时候结束 */
    public static long cooldownUntil(long nowMs, int streak) {
        return nowMs + channelCooldownMs(streak);
    }

    /** 现在是滞在通道冷却里吗 */
    public static boolean cooling(long nowMs, long busyUntilMs) {
        return busyUntilMs > nowMs;
    }

    /** 连续这么多次探测没答上来，就该让整队歇一下（见 {@link #FAIL_CLOSED_STREAK_FOR_COOLDOWN}） */
    public static boolean shouldCoolDown(int consecutiveFailClosed) {
        return consecutiveFailClosed >= FAIL_CLOSED_STREAK_FOR_COOLDOWN;
    }

    /**
     * 通道饱和时，这一项该等多久再回来（**一定 &gt; 0**）。
     *
     * <p>这是"杜绝 0ms 刷全队"的落点：旧代码被 {@code AbortPolicy} 拒单之后立刻返回，
     * worker 于是用微秒级的速度把队列里上千条项轮流撞一遍（现场 1,124 次拒单就是这么来的）。
     * 现在最坏也是 {@link #CHANNEL_COOLDOWN_BASE_MS} 毫秒。
     *
     * <p>抖动按路径算（确定性，方便单测）：同一目录的项拿到同一个抖动，本来就会被同一次
     * 探测一起答掉；不同目录错开，避免它们在同一毫秒一起醒来又撞一次。
     */
    public static long channelBusyDelayMs(int streak, String pathKey) {
        long base = channelCooldownMs(streak);
        if (base <= 0L) {
            base = CHANNEL_COOLDOWN_BASE_MS;
        }
        return base + jitterMs(pathKey);
    }

    /** 确定性抖动：0..{@link #CHANNEL_JITTER_MAX_MS}，同一个键永远得到同一个值 */
    public static long jitterMs(String pathKey) {
        if (pathKey == null || pathKey.isEmpty()) {
            return 0L;
        }
        long span = CHANNEL_JITTER_MAX_MS + 1L;
        return Math.floorMod(pathKey.hashCode(), (int) span);
    }

    /**
     * 探测连接（只用来发 PROPFIND/HEAD）的读超时。
     *
     * <p>取"硬截止 + 一点余量"（8 秒的截止 → 10 秒）：worker 在截止点就放弃（零字节
     * fail-closed），池线程在之后一两秒内被 socket 读超时放回来。那点余量是有用的 ——
     * 慢 PROPFIND 若在截止之后才答上来，它照样会把目录名单写进缓存，给同目录后面几十项用。
     *
     * <p>真正不能容忍的是默认那个 90 秒（还会换连接再试一次，最坏 180 秒）：期间
     * {@code Future.cancel(true)} 打断不了阻塞中的 socket 读，池里那几条线程就全被
     * 一条慢请求攥着 —— "探测池卡死"说到底就是这个数字。
     *
     * <p>夹在 [{@link #PROBE_READ_TIMEOUT_MIN_MS}, {@link WebDavTimeoutPolicy#META_READ_TIMEOUT_MS}]
     * 之间：再小会误杀掉正常的冷对象 PROPFIND，再大就超过元数据请求的既有预算。
     */
    public static int probeReadTimeoutMs(long probeDeadlineMs) {
        long wanted = probeDeadlineMs + PROBE_READ_MARGIN_MS;
        long clamped = Math.max(PROBE_READ_TIMEOUT_MIN_MS,
                Math.min(wanted, WebDavTimeoutPolicy.META_READ_TIMEOUT_MS));
        return (int) clamped;
    }
}
