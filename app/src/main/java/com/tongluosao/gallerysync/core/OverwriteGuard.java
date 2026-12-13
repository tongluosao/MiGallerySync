package com.tongluosao.gallerysync.core;

/**
 * 上传前的最后一道闸门：本地这份文件能不能覆盖远端**同名**的那个对象。
 *
 * <p>为什么需要它（2026-11 事故）：上传链路原来的判据只有"同路径"——远端有同名对象、
 * 字节不同就照常 PUT 覆盖。可一旦本地那张照片被系统/云相册换成了**低清高质量图**
 * （长度远小于原图），而相册又把它标脏重新入队，一次普通的 PUT 就会把 WebDAV 上那份
 * 完整原图永久盖掉：远端从此只剩一张缩略图，且再没有任何副本能还原。
 *
 * <p>所以覆盖不再默认放行，而是要求"这次覆盖说得通"：
 * <ul>
 *   <li>远端没有同名对象（或大小问不出来）→ 谈不上覆盖，照传；</li>
 *   <li>本地长度**小于**远端长度 → 无条件拒绝（{@link Decision#REFUSE_LOCAL_SHRUNK}）。
 *       这一档不看注册表，也不给"登记过的原图"开口子：本地这份比远端那份还小，说明本地
 *       这份只可能是瘦身/低清版本，把它 PUT 上去只会让远端变小 —— 而"原图替换原图"、
 *       "修复被截断的远端"这两条正当理由都要求**本地不小于远端**；</li>
 *   <li>远端长度与本地相同 → 是同一份大小的替换，交给既有的字节校验去判，不在这里拦；</li>
 *   <li>本地长度大于远端长度 → <b>只有</b>当本地这份就是注册表里登记的那条原图时才允许覆盖
 *       （正常的"原图替换原图"，以及远端那份被截断/损坏时的修复）；否则拒绝。</li>
 * </ul>
 *
 * <p>纯函数、不碰 Android API，规则可以逐条钉进单测。
 */
public final class OverwriteGuard {

    /** 这一项该不该把字节发出去 */
    public enum Decision {
        /** 照常上传（含覆盖写） */
        PROCEED,
        /** 拒绝上传：本地这份不是登记过的那条原图，而远端同名对象的长度与它不同 */
        REFUSE_NOT_REGISTERED_ORIGINAL,
        /**
         * 拒绝上传：本地这份**比远端小** —— 只可能是瘦身/低清版本。
         *
         * <p>这一档是无条件的（连"登记过的原图"也不放行）：本地比远端小的时候，PUT 上去
         * 的结果一定是"远端那份完整原图被换成一份更小的"，而那正是 2026-11 事故的样子。
         */
        REFUSE_LOCAL_SHRUNK
    }

    private OverwriteGuard() {
    }

    /**
     * 判定一次上传能不能落到远端同名对象上。
     *
     * <p>判定顺序就是安全边界，改顺序等于改语义：
     * <ol>
     *   <li>{@code !remoteExists} → 放行。没有同名对象，PUT 只是新建；</li>
     *   <li>{@code remoteLength <= 0} → 放行。"问不出来"（0 / 负数）绝不等于"长度不同"，
     *       证明不了有风险就不许拦 —— 拦错的代价是这一项永远传不上去；</li>
     *   <li>{@code localLength <= 0} → 放行。本地长度不可用时这里没有可比的东西
     *       （空文件 / 全 0 载荷在别处已经拦下），不在这里做二次判定；</li>
     *   <li>{@code localLength < remoteLength} → 拒绝（{@link Decision#REFUSE_LOCAL_SHRUNK}）。
     *       **这一档不看 {@code localIsRegisteredOriginal}**：本地比远端小，怎么解释都是
     *       "用更小的一份盖掉更大的那份"，而那正是要杜绝的事；</li>
     *   <li>{@code remoteLength == localLength} → 放行。长度相同说明"大小没变"，
     *       是不是同一份字节由既有的 skip / 回读校验负责，与覆盖守卫无关；</li>
     *   <li>{@code localLength > remoteLength}：{@code localIsRegisteredOriginal} 为真才放行
     *       （原图替换原图，或远端那份被截断后的修复），否则拒绝。</li>
     * </ol>
     *
     * @param remoteExists              远端是否<b>确实</b>有同名对象；"问不出来"必须传 false
     * @param remoteLength              远端对象长度；&lt;= 0 表示存在但大小未知（含 -1 未知）
     * @param localLength               本地待传文件长度；&lt;= 0 表示不可用
     * @param localIsRegisteredOriginal 本地这份是不是注册表里那条原图（远端路径 + 长度，
     *                                  登记了摘要时还包括 SHA-256）
     */
    public static Decision decide(boolean remoteExists, long remoteLength, long localLength,
                                  boolean localIsRegisteredOriginal) {
        if (!remoteExists) {
            return Decision.PROCEED;
        }
        if (remoteLength <= 0L) {
            return Decision.PROCEED;
        }
        if (localLength <= 0L) {
            return Decision.PROCEED;
        }
        if (localLength < remoteLength) {
            return Decision.REFUSE_LOCAL_SHRUNK;
        }
        if (remoteLength == localLength) {
            return Decision.PROCEED;
        }
        return localIsRegisteredOriginal
                ? Decision.PROCEED
                : Decision.REFUSE_NOT_REGISTERED_ORIGINAL;
    }

    /** 这个结论是不是"拒绝上传"（两条拒绝路径都要按"跳过"收尾并落冷却账） */
    public static boolean isRefusal(Decision decision) {
        return decision == Decision.REFUSE_LOCAL_SHRUNK
                || decision == Decision.REFUSE_NOT_REGISTERED_ORIGINAL;
    }

    /** 拒绝时的原因标签（写日志与拒传账本用，小写下划线） */
    public static String describe(Decision decision) {
        if (decision == Decision.REFUSE_LOCAL_SHRUNK) {
            return "local_shrunk";
        }
        if (decision == Decision.REFUSE_NOT_REGISTERED_ORIGINAL) {
            return "not_registered_original";
        }
        return "proceed";
    }

    /**
     * 本地这一份是不是注册表登记的那条原图的**瘦身版**：登记的原图比本地这份大。
     *
     * <p>这一条**不需要远端观测**，所以探测超时 / 探测通道被拒 / {@code skip_existing} 关掉
     * 时同样成立 —— 那几种情况恰恰是覆盖闸门唯一"看不见远端"的时刻，而注册表里那条
     * {@code originalLength} 就是"远端那份原图有多大"的权威记录。
     *
     * <p>长度未知（{@code <= 0}）时返回 false：旧数据、接管登记都可能没有可靠长度，
     * 不能凭"0 比任何数都小"去拦上传。
     */
    public static boolean isShrunkOfRegisteredOriginal(long recordedLength, long localLength) {
        return recordedLength > 0L && localLength > 0L && localLength < recordedLength;
    }

    /**
     * 本地这一份是不是注册表里登记的那条远端原图（长度 + 可选摘要）。
     *
     * <p>长度对不上就判否，不为了判否去读整个文件：{@code recordedSha256} 为空表示这条登记
     * 没留下摘要，此时长度相同即可认；有摘要时本地摘要必须算过且一致（忽略大小写）。
     *
     * @param recordedLength 登记时的原图长度
     * @param localLength    本地待传文件长度
     * @param recordedSha256 登记的 SHA-256；null / 空表示未记录
     * @param localSha256    本次上传前算出的本地 SHA-256；null 表示没算
     */
    public static boolean isRegisteredOriginal(long recordedLength, long localLength,
                                               String recordedSha256, String localSha256) {
        if (recordedLength != localLength) {
            return false;
        }
        if (recordedSha256 == null || recordedSha256.isEmpty()) {
            return true;
        }
        return localSha256 != null && recordedSha256.equalsIgnoreCase(localSha256);
    }
}
