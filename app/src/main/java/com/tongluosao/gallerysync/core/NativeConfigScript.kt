package com.tongluosao.gallerysync.core

/**
 * 往 {@code /data/data/com.miui.gallery/files/mgs/config.json} 读写配置用的 shell 拼装。
 *
 * <p>纯字符串拼装，不碰 Android 也不碰进程：这样可以断言"到底会执行哪条命令"，
 * 而不是等装了真机才发现权限位写错了。
 *
 * <p>写入走"临时文件 + mv"：直接 {@code > config.json} 一旦中途被杀，
 * 引擎读到的就是半截 JSON（config_invalid 一票否决，整轮恢复/上传都停），
 * 而 mv 在同一文件系统内是原子的，读到的永远是完整旧版或完整新版。
 *
 * <p>权限位复制目录的属主并固定 0640：config.json 里可能有 WebDAV 凭据，
 * 不能 0644 让同机任何 App 都能读，也不能留成 root:root 让相册自己读不了。
 */
object NativeConfigScript {

    /** 引擎的配置文件路径（root 可写，相册 uid 可读） */
    const val CONFIG_PATH = "/data/data/com.miui.gallery/files/mgs/config.json"

    /** 读取时"文件不存在"的标记：su 的退出码区分不了"文件缺失"和"命令失败" */
    const val MISSING_MARKER = "__mgs_missing__"

    const val EXIT_MKDIR = 11

    const val EXIT_WRITE = 12

    const val EXIT_CHMOD = 13

    const val EXIT_CHOWN = 14

    const val EXIT_RENAME = 15

    /** 只允许绝对路径里出现这些字符：路径是常量，宁可拒绝也不猜 shell 转义 */
    private val SAFE_PATH = Regex("^/[A-Za-z0-9._/-]*$")

    private const val DOLLAR = "$"

    fun isSafePath(path: String): Boolean =
        path.length in 2..MAX_PATH_LENGTH && SAFE_PATH.matches(path) && !path.contains("..")

    /** 读文件；不存在就打印标记，两者都以 0 退出，便于调用方分开判断 */
    fun readScript(path: String = CONFIG_PATH): String {
        require(isSafePath(path)) { "unsafe config path" }
        val file = quote(path)
        return "if [ -f $file ]; then cat $file; else echo $MISSING_MARKER; fi\n"
    }

    /**
     * 用 stdin 覆盖写配置文件。
     *
     * <p>脚本自身不含 JSON —— JSON 走 stdin 被 {@code cat >} 接走，
     * 这样凭据不会出现在 /proc/<pid>/cmdline 里。
     */
    fun writeScript(path: String = CONFIG_PATH): String {
        require(isSafePath(path)) { "unsafe config path" }
        val file = quote(path)
        val directory = quote(parentOf(path))
        val staged = quote(path + ".new")
        // A directory created by su would otherwise be root-owned on first use.
        val ownership = if (path == CONFIG_PATH) """
            owner=@@D@@(stat -c %u:%g /data/data/com.miui.gallery) || exit $EXIT_CHOWN
            chown "@@D@@owner" /data/data/com.miui.gallery/files $directory || exit $EXIT_CHOWN
            restorecon /data/data/com.miui.gallery/files $directory 2>/dev/null || true
        """.trimIndent() else ""
        return """
            set -e
            mkdir -p $directory || exit $EXIT_MKDIR
            $ownership
            umask 077
            cat > $staged || exit $EXIT_WRITE
            chmod 0640 $staged || exit $EXIT_CHMOD
            chown "@@D@@(stat -c %u $directory)":"@@D@@(stat -c %g $directory)" $staged || exit $EXIT_CHOWN
            mv -f $staged $file || exit $EXIT_RENAME
            restorecon $file 2>/dev/null || true
        """.trimIndent().replace("@@D@@", DOLLAR) + "\n"
    }

    /** 退出码 → 短令牌，只进日志与 UI 状态行，不含任何命令文本 */
    fun reasonOf(exitCode: Int): String = when (exitCode) {
        EXIT_MKDIR -> "mkdir_failed"
        EXIT_WRITE -> "write_failed"
        EXIT_CHMOD -> "chmod_failed"
        EXIT_CHOWN -> "chown_failed"
        EXIT_RENAME -> "rename_failed"
        else -> "exit_" + exitCode
    }

    private fun parentOf(path: String): String = path.substringBeforeLast('/').ifEmpty { "/" }

    private fun quote(value: String): String = "\"" + value + "\""

    private const val MAX_PATH_LENGTH = 512
}
