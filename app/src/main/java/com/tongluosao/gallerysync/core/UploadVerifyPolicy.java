package com.tongluosao.gallerysync.core;

/**
 * 复核（"字节真的落盘了吗"）的两个纯判据：时限，以及"什么时候才配写远端旁车"。
 *
 * <p>为什么单独抽出来：这两条都是**一次判错就永久错**的方向 ——
 * <ul>
 *   <li>时限用错时间基准（曾经用含深睡的 {@code elapsedRealtime()} 去减单调钟）时，
 *       设备只要深睡过 30 秒，异步复核就永远跳过字节回读、直接记成功；</li>
 *   <li>旁车（{@link RemoteHashes}）里的摘要是**发送前对本地文件**算的，它只证明"我发了什么"。
 *       没回读核对就写，等于给一次损坏的上传盖章，而空间优化随后会删掉本地原图。</li>
 * </ul>
 * 判据本身是纯函数，搬出来钉进单测，避免下次改时间基准时又静默放过。
 */
final class UploadVerifyPolicy {

    /**
     * 异步复核的总时限：超过就按"长度已确认、字节未回读"记成功，避免慢服务器把复核线程占死。
     *
     * <p>计时的两端必须同源（{@link UploadQueue} 里的 {@code nowMs()}，即
     * {@link System#nanoTime()}）：那是单调钟，不含深睡、也不会被校时拉成负数。
     */
    static final long VERIFY_DEADLINE_MS = 30_000L;

    private UploadVerifyPolicy() {
    }

    /**
     * 这次复核是不是已经超过时限（严格大于；正好到点仍按"没超时"处理）。
     *
     * @param elapsedMs 用**单调钟**算出的耗时；负数（时钟基准被换过）按 0 处理
     */
    static boolean deadlineExceeded(long elapsedMs) {
        return Math.max(elapsedMs, 0L) > VERIFY_DEADLINE_MS;
    }

    /**
     * 复核成功之后能不能写远端旁车：**只有字节被回读核对过**才行。
     *
     * <p>超时成功（{@code bytesVerified=false}）与"只做 HEAD 比长度"的成功都不写：
     * 旁车是给下一次空间优化前的校验用的快速通道，写错了就再也没有第二份可比对。
     */
    static boolean mayWriteRemoteHash(boolean bytesVerified) {
        return bytesVerified;
    }
}
