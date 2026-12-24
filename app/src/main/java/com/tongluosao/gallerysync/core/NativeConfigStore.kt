package com.tongluosao.gallerysync.core

/**
 * config.json 的读写门面。
 *
 * <p>只做"读出来 → 改一节 → 写回去"这件事，不含任何 UI 状态；真正的 shell 由
 * [RootShell] 执行，单测里塞一个假的就能覆盖所有失败分支（没有 root、文件缺失、
 * 半截 JSON、chmod 失败……）。
 *
 * <p>三条硬规矩：
 * 1. 读失败/没有 root 时**绝不允许写**：宁可让用户看到"读不到配置"，也不能拿一份
 *    空文档覆盖掉引擎里现有的 upload/webdav 配置。
 * 2. 解析不合法一律当"不可用"，不猜、不修补。
 * 3. 写失败要能说出是哪一步（mkdir/chmod/chown/mv），否则用户只能看到"保存失败"。
 */
class NativeConfigStore(
    private val shell: RootShell = SuRootShell(),
    private val path: String = NativeConfigScript.CONFIG_PATH
) {

    /** All three editors share one file and one staging path. */
    fun update(edit: (Map<String, Any?>?) -> Map<String, Any?>?): Read =
        synchronized(NativeConfigStore::class.java) {
            val current = read()
            if (current is Read.Unavailable) return@synchronized current
            val base = (current as? Read.Present)?.document
            val next = edit(base)
            if (next == null || next == base) return@synchronized current
            when (val saved = write(NativeJsonWriter.encode(next))) {
                Write.Ok -> Read.Present(next)
                is Write.Failed -> Read.Unavailable(saved.reason)
            }
        }

    sealed interface Read {

        /** 文件存在且是合法 JSON 对象 */
        data class Present(val document: Map<String, Any?>) : Read

        /** 文件不存在：引擎会按默认 read_only 跑，UI 可以从空白配置开始 */
        data object Missing : Read

        /** 读不到：no_root / config_invalid / 具体退出码 */
        data class Unavailable(val reason: String) : Read
    }

    sealed interface Write {

        data object Ok : Write

        data class Failed(val reason: String) : Write
    }

    fun read(): Read {
        val result = try {
            shell.exec(NativeConfigScript.readScript(path))
        } catch (unavailable: RootUnavailableException) {
            return Read.Unavailable(unavailable.message ?: REASON_NO_ROOT)
        }
        if (!result.ok) return Read.Unavailable(NativeConfigScript.reasonOf(result.exitCode))
        val text = result.output.trim()
        if (text == NativeConfigScript.MISSING_MARKER) return Read.Missing
        val document = parseDocument(text) ?: return Read.Unavailable(REASON_CONFIG_INVALID)
        return Read.Present(document)
    }

    /** 原样写入一份 JSON 文本（调用方负责先合并好） */
    fun write(text: String): Write {
        val result = try {
            shell.exec(NativeConfigScript.writeScript(path), text)
        } catch (unavailable: RootUnavailableException) {
            return Write.Failed(unavailable.message ?: REASON_NO_ROOT)
        }
        return if (result.ok) Write.Ok else Write.Failed(NativeConfigScript.reasonOf(result.exitCode))
    }

    /**
     * 把 [config] 合并进 [base] 并写盘。
     *
     * <p>[base] 必须是刚刚读到的那份文档（或 null 表示文件本来不存在）——
     * 绝不"重新读一遍再写"，否则并发下会把别人刚写进去的键覆盖掉。
     */
    fun save(config: RestoreConfig, base: Map<String, Any?>?): Write =
        write(NativeJsonWriter.encode(config.applyTo(base)))

    /** 解析成有序字符串键 Map；不是对象就返回 null（调用方据此报 config_invalid） */
    private fun parseDocument(text: String): Map<String, Any?>? {
        val value = try {
            NativeJson.read(text)
        } catch (invalid: NativeJson.Invalid) {
            return null
        }
        val raw = value as? Map<*, *> ?: return null
        val out = LinkedHashMap<String, Any?>(raw.size)
        for ((key, entry) in raw) {
            out[key as? String ?: return null] = entry
        }
        return out
    }

    companion object {

        const val REASON_NO_ROOT = "no_root"

        const val REASON_CONFIG_INVALID = "config_invalid"
    }
}
