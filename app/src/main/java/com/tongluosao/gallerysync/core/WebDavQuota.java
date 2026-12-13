package com.tongluosao.gallerysync.core;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * RFC 4331 配额（{@code quota-available-bytes} / {@code quota-used-bytes}）的解析。
 *
 * <p>为什么把解析单独拆出来：{@link WebDavClient#quota()} 那一侧只能证明"请求发出去了"，
 * 真正容易出错的是把服务器回的 XML 认对 —— 前缀名由服务器决定（OpenList 用 {@code D:}，
 * 别的服务用 {@code d:}，也有完全不带的），两个字段可能落在**不同的 propstat** 里
 * （RFC 4918 允许按属性分组），还允许整个属性缺席（服务器不实现配额）。
 * 这些情况全在这一个纯函数里判完，单测直接喂 XML，不需要网络。
 *
 * <p>解析**永不抛异常**：配额只是进度页上的一行参考信息，服务器回一页 HTML 错误页、
 * 半截响应、或者一个 {@code 999999999999999999999} 这种超长数字，都不该影响进度页本身。
 * 认不出来就是"未知"（{@link Optional#empty()}）。
 */
public final class WebDavQuota {

    /**
     * 进度页上同一份配额的最短复用时间。
     *
     * <p>进度页 1Hz 走时钟、2Hz 收帧，刷新频率远高于配额变化的频率；PROPFIND 是元数据
     * 请求，每帧都问一次等于每秒往服务器打一次（还会把队列正在用的连接挤掉）。
     * 60 秒既能让"刚传完一批照片"之后看到的数字还算新，又把额外请求压到每分钟一次。
     */
    public static final long CACHE_TTL_MS = 60_000L;

    /**
     * 命名空间前缀由服务器决定，所以只认标签名的尾巴。
     *
     * <p>闭合标签也一起要求：断流的响应（配额恰好出现在后半段，前半段已经读丢了）
     * 不能靠"看见开始标签"就当成一个值 —— 那正是把半份 XML 当完整数据的经典错法。
     * 值的两侧允许空白与换行（服务器会把属性排版成多行）。
     */
    private static final Pattern AVAILABLE = Pattern.compile(
            "<[A-Za-z0-9]*:?quota-available-bytes[^>]*>\\s*([^<]*)\\s*</[A-Za-z0-9]*:?quota-available-bytes\\s*>",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern USED = Pattern.compile(
            "<[A-Za-z0-9]*:?quota-used-bytes[^>]*>\\s*([^<]*)\\s*</[A-Za-z0-9]*:?quota-used-bytes\\s*>",
            Pattern.CASE_INSENSITIVE);

    /**
     * 一次配额查询的结果。
     *
     * <p>两个字段各自可缺：RFC 4331 没有要求服务器同时给两个（也允许给 {@code -1}
     * 表示"无限制/未知"）。所以 {@code -1} 在类里就是"这一项没问到"，
     * 而不是"零字节"。
     */
    public static final class Quota {
        /** 剩余可用字节；{@code -1} 表示服务器没给（或无限制） */
        public final long availableBytes;
        /** 已用字节；{@code -1} 表示服务器没给 */
        public final long usedBytes;

        public Quota(long availableBytes, long usedBytes) {
            this.availableBytes = availableBytes;
            this.usedBytes = usedBytes;
        }

        public boolean hasAvailable() {
            return availableBytes >= 0L;
        }

        public boolean hasUsed() {
            return usedBytes >= 0L;
        }

        /**
         * 配额总量 = 可用 + 已用。
         *
         * <p>缺任何一项都返回 {@code -1}：拿"可用"当总量会把进度页写成"可用 100 GB / 总量
         * 100 GB"，明明已经用过的那部分被吃掉了。两个数相加溢出时同样按未知处理。
         */
        public long totalBytes() {
            if (!hasAvailable() || !hasUsed()) {
                return -1L;
            }
            long total = availableBytes + usedBytes;
            return total < 0L ? -1L : total;
        }

        @Override
        public String toString() {
            return "Quota{available=" + availableBytes + ", used=" + usedBytes + "}";
        }
    }

    private WebDavQuota() {
    }

    /**
     * 从 PROPFIND 的响应体里取配额。
     *
     * <p>只看两个字段的值，不看 {@code <D:status>}：Recursive/多 propstat 的响应里，
     * 属性所在的那一段通常就是 200 propstat，而错误 propstat 里不会出现这两个元素。
     * 真按段去校验 status 只会把"服务器把两个属性分在两段"这种合法响应判掉。
     *
     * @param xml 响应体原文；{@code null}/空串按"没问到"处理
     * @return 至少解析出其中一项时返回结果；两个都缺、或都非法时返回空
     */
    public static Optional<Quota> parse(String xml) {
        if (xml == null || xml.isEmpty()) {
            return Optional.empty();
        }
        long available = firstValue(AVAILABLE.matcher(xml));
        long used = firstValue(USED.matcher(xml));
        if (available < 0L && used < 0L) {
            return Optional.empty();
        }
        return Optional.of(new Quota(available, used));
    }

    /**
     * 取第一个能认出来的值。
     *
     * <p>非法值（非数字、负数、超出 long）一律当"这一项没给"，而不是当 0 ——
     * 0 在配额里是个有意义的答案（磁盘满了），不能拿它冒充"不知道"。
     */
    private static long firstValue(Matcher matcher) {
        if (!matcher.find()) {
            return -1L;
        }
        String raw = matcher.group(1).trim();
        if (raw.isEmpty()) {
            return -1L;
        }
        try {
            long value = Long.parseLong(raw);
            return value >= 0L ? value : -1L;
        } catch (NumberFormatException e) {
            return -1L;
        }
    }
}
