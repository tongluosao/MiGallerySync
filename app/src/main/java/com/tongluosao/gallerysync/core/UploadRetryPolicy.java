package com.tongluosao.gallerysync.core;

import java.net.UnknownHostException;

/**
 * 上传失败之后"下一次什么时候再试"的全部判定：服务器级冷却、放弃档翻倍、路径写锁退避、
 * 环境退避，以及"这次失败到底算哪一类"。
 *
 * <p>为什么单独抽出来：这些规则原先散在 {@link UploadQueue} 的私有常量与
 * {@code scheduleRetry}/{@code schedulePathLocked}/{@code envCooldown} 里，**一条单测都没有**，
 * 而它们的量级直接决定"一次抖动会不会让整队停半小时"、"一个被锁住的 605MB 视频会不会
 * 在十一分钟里白烧 3GB 上行"。判定本身是纯算术与因果链扫描，不碰队列状态、不碰 Android
 * API，于是原样搬到这里，调用点逐字替换（本次为行为等价抽取，不修正量纲与阈值）。
 *
 * <p>三条互相独立的退避，时间尺度完全不同，**不能合成一条**：
 * <ul>
 *   <li>服务器级冷却（{@link #COOLDOWN_BASE}，15s～3min）：抖动一下就好；</li>
 *   <li>这一项自己重试用尽（{@link #RETRY_GIVE_UP} 起，逐级翻倍到 6 小时）：只放远它自己；</li>
 *   <li>设备/环境故障（{@link #ENV_COOLDOWN_BASE} 起，60s～30min）：整队等，且**不计入**
 *       {@code attempts}，否则一次 20 分钟的 DNS 故障会把整批项推到几小时后。</li>
 * </ul>
 */
final class UploadRetryPolicy {

    /** 服务器级冷却的起点；也是"同一轮并发失败并成一次"的时间闸门窗口。 */
    static final long COOLDOWN_BASE = 15_000L;
    /** 服务器级冷却的上限：抖动最多停 3 分钟，再长就该让位给别的链路。 */
    static final long COOLDOWN_MAX = 3 * 60_000L;
    /** 重试次数用尽后的长间隔：只针对这一项，不再拖累整队。 */
    static final long RETRY_GIVE_UP = 30 * 60_000L;
    /**
     * 放弃之后的间隔上限：每再失败一轮就翻一倍，封顶 6 小时。
     *
     * <p>6 小时是"既不放弃这项、也不再拿它换流量"之间的折中 —— 服务器换了、限流解了、
     * 大文件被放行了，半天之内一定会被再试一次；而每 6 小时最多只付一个请求体。
     */
    static final long RETRY_GIVE_UP_MAX = 6 * 60 * 60_000L;

    /**
     * 撞上"远端路径写锁"（HTTP 423）之后的首次退避。
     *
     * <p>为什么第一次就要 5 分钟，而不是跟普通退避一样 15 秒起：423 不是"抖一下就好了"，
     * 它是服务器进程内那条路径的写锁还没释放（OpenList 用 {@code webdav.NewMemLS()}，纯内存锁）。
     * 而每一次尝试的代价是**一整个请求体**——因为 OpenList 是读完 body 才判锁的。
     * 真机实测：605MB 的视频在 11 分钟里被普通退避推着重试 5 次，白烧 3.0GB 上行，
     * 远端一个字节都没多。5 分钟起手，就是让"锁还占着"这种情况不再被反复试探。
     */
    static final long PATH_LOCK_FIRST_DELAY = 5 * 60_000L;
    /** 同一条路径反复撞锁时的间隔上限，与 {@link #RETRY_GIVE_UP_MAX} 一致（6 小时）。 */
    static final long PATH_LOCK_MAX_DELAY = 6 * 60 * 60_000L;
    /**
     * 估"这条锁大概还要攥多久"时用的速率：**0.4MB/s，取实测最坏那一档**。
     *
     * <p>依据（2026-10-06 服务端 + 客户端双侧实测）：锁在"服务器把整份文件推给移动云盘"
     * 期间一直被攥着，而那一档的吞吐是 605MB → 约 24 分钟、1.32GB → 实测 56m30s
     * （≈0.42MB/s）；只有 1GB 以下的文件才量到 3.9MB/s。取最坏档 = 宁可多等，
     * 绝不再白烧一份上行。
     */
    static final long PATH_LOCK_RATE_BYTES_PER_SEC = 400L * 1024L;
    /**
     * 按大小估出来的等待上限。取 60 分钟而不是 30：实测 1.32GB 那笔锁了 56m30s，
     * 卡在 30 分钟会让它下一次仍然撞在锁上 —— 而那一撞的代价是一整份 1.32GB。
     */
    static final long PATH_LOCK_GUESS_MAX = 60 * 60_000L;
    /**
     * 多大的文件值得在发送前先花几百字节探一次锁。
     *
     * <p>只读 HEAD 探测换来的是"不必白烧一整份文件"，所以门槛越低越省流量；但每一项都探
     * 就多一次往返。取 4MB：这个量级以下最坏损失只有几 MB，而它以上一次白烧就是几十
     * 到几百 MB。已经撞过锁的路径**无视**这个门槛。
     */
    static final long PATH_LOCK_PROBE_MIN_BYTES = 4L * 1024 * 1024;

    /** "设备这一层"出问题时的整队退避起点（与服务器级冷却分开，见类注释）。 */
    static final long ENV_COOLDOWN_BASE = 60_000L;
    /** 环境退避的上限：运营商/路由/VPN 的问题几分钟内好不了，但也不该停更久。 */
    static final long ENV_COOLDOWN_MAX = 30 * 60_000L;

    /**
     * 探测<b>没答上来</b>（超时 / 异常）时，这一项该等多久再试 —— {@code fail-closed} 的退避起点。
     *
     * <p>与上面三条退避分开成第四类，因为它是**唯一一条"什么都没发出去"的退避**：没有请求体
     * 被浪费、服务器也没有被压着，代价只有一次探测往返。所以起点可以比撞锁（5 分钟）短得多：
     * 30 秒。反过来也不能贴着重试 —— 探测超时通常意味着"探测通道正被慢 PROPFIND 占满"
     * （单线程 {@code PROBE_POOL} + 大目录上 6.8 秒起的代价），立刻重试只会继续抢那条通道。
     */
    static final long PROBE_FAIL_CLOSED_BASE = 30_000L;
    /**
     * fail-closed 退避的上限：30 分钟。
     *
     * <p>比撞锁/放弃档（6 小时）短得多是有意的：这一档的项**完全没试过上传**，它被挡住的
     * 唯一原因是"不知道远端有没有同名原图"。服务器一旦缓过来（或目录列不出来那次抖动过去），
     * 它就该尽快被放行；拖到 6 小时等于让它白等半天。
     */
    static final long PROBE_FAIL_CLOSED_MAX = 30 * 60_000L;

    private UploadRetryPolicy() {
    }

    /**
     * 撞锁后第一次该等多久 —— **按这一项的大小算**。
     *
     * <p>为什么必须按大小算（2026-10-06 实测的完整机制）：OpenList 判写锁是在**读完请求体
     * 之后**，然后才把整份文件推给移动云盘 —— 也就是说**锁是在"推给网盘"这段时间里被攥着的**，
     * 而这段时间与文件大小成正比。于是出现了最要命的一种自撞：**我们自己的上一次尝试就是
     * 锁的持有者**。605MB 那项发完整份后去推网盘（要 20 多分钟），而普通退避 15~30 秒就把
     * 第二次尝试送上去了 —— 第二次发完 605MB，正好撞上第一次还没放掉的锁，回 423。
     *
     * <p>注意这里保持原有的量纲写法（{@code size / RATE} 的结果直接与该毫秒下限比较），
     * 本次只做等价抽取，不改动数值行为。
     */
    static long firstPathLockDelay(long size) {
        long guess = size / PATH_LOCK_RATE_BYTES_PER_SEC;
        return Math.min(Math.max(guess, PATH_LOCK_FIRST_DELAY), PATH_LOCK_GUESS_MAX);
    }

    /**
     * 已放弃的项再失败一次，该等多久。
     *
     * @param rounds 这是第几次"放弃"（0 = {@code max_retry} 刚好用尽的那一次）
     */
    static long giveUpDelay(int rounds) {
        int shift = Math.min(Math.max(rounds, 0), 5);
        return Math.min(RETRY_GIVE_UP << shift, RETRY_GIVE_UP_MAX);
    }

    /**
     * 服务器级冷却档位对应的间隔（15s / 30s / 60s / 120s / 180s 封顶）。
     *
     * <p>档位来自 {@code bumpCooldown()}（1..8）。下界钳到 1 是有意的：成功会把档位清零，
     * 清零后紧接着的失败也至少要退避一档，否则等于原地立刻重试。
     */
    static long cooldownDelay(int cooldown) {
        int shift = Math.min(Math.max(cooldown - 1, 0), 8);
        return Math.min(COOLDOWN_BASE << shift, COOLDOWN_MAX);
    }

    /**
     * 环境退避档位对应的间隔：60s / 2min / 5min / 15min / 30min（封顶）。
     *
     * <p>用倍率而不是纯位移：环境故障好得慢，前几档要够快才算"还在试"。
     */
    static long envCooldownDelay(int level) {
        long[] ladder = {ENV_COOLDOWN_BASE, 2 * 60_000L, 5 * 60_000L, 15 * 60_000L,
                ENV_COOLDOWN_MAX};
        int index = Math.min(Math.max(level, 1) - 1, ladder.length - 1);
        return ladder[index];
    }

    /**
     * 撞上路径写锁之后的退避间隔：第一次按大小估，之后逐级翻倍到 6 小时。
     *
     * @param alreadyGivenUp 这一项在撞锁之前就已经用尽重试（{@code attempts >= max_retry}）：
     *                       那种项本来就该按"放弃档"慢慢试，撞锁不该反倒给它挣回一次快速重试
     */
    static long pathLockDelay(int strikes, boolean alreadyGivenUp, long size) {
        if (alreadyGivenUp) {
            return Math.min(giveUpDelay(strikes - 1), PATH_LOCK_MAX_DELAY);
        }
        if (strikes <= 1) {
            return firstPathLockDelay(size);
        }
        return Math.min(firstPathLockDelay(size) << Math.min(strikes - 1, 5),
                PATH_LOCK_MAX_DELAY);
    }

    /**
     * 探测没答上来、按 fail-closed 退避时，这一项该等多久（30s 起，逐级翻倍到 30 分钟）。
     *
     * @param strikes 连续第几次"探测没答上来"（1 = 本次）
     */
    static long probeFailClosedDelay(int strikes) {
        int shift = Math.min(Math.max(strikes - 1, 0), 6);
        return Math.min(PROBE_FAIL_CLOSED_BASE << shift, PROBE_FAIL_CLOSED_MAX);
    }

    /** 这一项值不值得在发送前先花一个 HEAD 探一次锁。 */
    static boolean worthLockProbe(long size, boolean struckBefore) {
        return size >= PATH_LOCK_PROBE_MIN_BYTES || struckBefore;
    }

    /**
     * 这次失败是不是"远端那条路径正被别人写"（HTTP 423 Locked）。
     *
     * <p>为什么不按普通失败重试（2026-10-06 真机实测，代价很大）：OpenList 的 WebDAV 是
     * **读完整个请求体之后**才判写锁的，所以 423 回来的时候**那一整份上行已经烧掉了**。
     * 实测一个 605,134,181 字节的视频：14:10:30 第 1 次 sent=605134181 → 423，
     * 之后每 2 分钟一次，十一分钟里烧掉 **3.0GB 上行**，远端仓库一个字节都没多。
     * 普通退避（15s/30s…）会把这种失败当"重试就好了"，正是它把 5 次机会在 11 分钟内用光。
     *
     * <p>状态码是硬判据；{@code server=Locked} 是 OpenList 回的短语，作补充。
     * 因果链最多看 8 层（防止异常链自环/超深时把线程拖住）。
     */
    static boolean isPathLocked(Throwable error) {
        if (error instanceof PathLockedException) {
            // 探针判出来的，确定无疑，不必再走字符串匹配
            return true;
        }
        Throwable cursor = error;
        for (int depth = 0; cursor != null && depth < 8; depth++) {
            String msg = cursor.getMessage();
            if (msg != null) {
                if (msg.contains("code=423") || msg.contains("server=Locked")) {
                    return true;
                }
            }
            if (cursor.getCause() == cursor) {
                break;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    /**
     * 这个失败是不是"设备/环境这一层"的问题，而不是"这一项传不动"。
     *
     * <p>判据只有一个：**地址没解析出来**（{@link UnknownHostException} 在因果链上）。
     * 它意味着请求连发都没发出去，跟文件大小、跟服务器状态都无关；把它算成这一项的失败，
     * 就是在环境故障期间替用户把整个备份队列往后推。
     * 明确**不含**读超时与连接中断 —— 那些可能真的是这一项（尤其是大文件）传不动。
     */
    static boolean isEnvironmentFailure(Throwable error) {
        Throwable cursor = error;
        for (int depth = 0; cursor != null && depth < 8; depth++) {
            if (cursor instanceof UnknownHostException) {
                return true;
            }
            if (cursor.getCause() == cursor) {
                break;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    /**
     * "这条路径被锁着"——由**只读 HEAD 探测**判出来的，一个字节的正文都没发。
     *
     * <p>单独一个类型是为了让日志与统计能把它和"真的发了整份文件才收到 423"分开：
     * 后者白烧了一整份上行，前者只花了一个空请求。两者都进
     * {@code UploadQueue.schedulePathLocked}，但只有前者是"没有代价的等待"。
     */
    static final class PathLockedException extends java.io.IOException {
        PathLockedException(String message) {
            super(message);
        }
    }
}
