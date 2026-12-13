package com.tongluosao.gallerysync.core;

import java.util.Map;

/**
 * 一次远端对象观测：这个名字在不在、大小是多少 —— 以及由它得出的两条判定。
 *
 * <p>为什么单独抽出来：原先这是 {@link UploadQueue} 里的一个私有结构体，加三个内联表达式：
 * <ul>
 *   <li>探测命中（要不要跳过上传）：{@code present && (size < 0 || size == localSize)}；</li>
 *   <li>目录名单里按名字取：{@code remote.get(name)}（不在名单里 = 没有）；</li>
 *   <li>对象级探测（PROPFIND Depth 0 / 直问）的三种返回值映射。</li>
 * </ul>
 * 这三条都是纯函数，却直接决定"少传一次就是丢文件"的方向，所以搬到这里钉进单测。
 *
 * <p>取值口径与 {@code WebDavClient.propfindSize} 一致：正数 = 对象字节数，
 * {@code 0} = 存在但大小问不出来，{@code -1} = 明确不存在，其它负数 = 问不出来。
 */
final class RemoteStat {

    /** 远端目录名单里出现了这个名字（或对象级探测拿到了正的大小）。 */
    final boolean present;
    /** &gt;0 已知大小；0 存在但大小未知；-1 不知道 / 不存在。 */
    final long size;

    private RemoteStat(boolean present, long size) {
        this.present = present;
        this.size = size;
    }

    /** 没有这个名字，或问不出来 —— 两者的结论相同（照传）。 */
    static RemoteStat absent() {
        return new RemoteStat(false, -1L);
    }

    /** 观测到了这个名字，并带上了服务器给出的字节数（0 = 有名字但没给长度）。 */
    static RemoteStat present(long size) {
        return new RemoteStat(true, size);
    }

    /** 目录名单（名字 → 大小）里这一项；不在名单里就是"没有"。 */
    static RemoteStat of(Map<String, Long> sizes, String name) {
        Long value = sizes == null ? null : sizes.get(name);
        return value == null ? absent() : present(value);
    }

    /**
     * 对象级探测（{@code propfindSize}）的返回值映射：{@code -1} 与更小的负数都算"没有"，
     * {@code 0} 是"有名字但大小问不出来"，正数是已知大小。
     */
    static RemoteStat ofObjectProbe(long reportedSize) {
        return reportedSize <= -1L ? absent() : present(reportedSize);
    }

    /**
     * 目录列举不可用时那次"直问"的返回值映射：只把 {@code -1} 当"没有"，
     * 其它值（含 {@code -2}）都按"观测到了"带出去 —— 与老实现
     * {@code new RemoteStat(directSize != -1L, directSize)} 逐字等价。
     */
    static RemoteStat ofDirectProbe(long reportedSize) {
        return new RemoteStat(reportedSize != -1L, reportedSize);
    }

    /** 大小未知时按老行为放宽（只认名字），大小已知时必须相等。 */
    boolean matchesLocalSize(long localSize) {
        return size < 0L || size == localSize;
    }

    /**
     * 探测的结论：远端**确实有**这一份（名字 + 大小都对上）才允许跳过上传。
     *
     * <p>大小未知（{@code < 0}）按名字放行是历史行为；但 {@code size == 0}
     * （"存在但长度问不出来"）**不算命中** —— 那正是"同名但内容未知"的情形，
     * 跳过它等于把一份没验证过的东西记成备份完成。
     */
    boolean existsForProbe(long localSize) {
        return present && matchesLocalSize(localSize);
    }
}
