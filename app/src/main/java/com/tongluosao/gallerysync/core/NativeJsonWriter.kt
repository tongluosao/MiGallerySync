package com.tongluosao.gallerysync.core

/**
 * config.json 用的最小 JSON 写入器，与 [NativeJson] 的读取侧配对。
 *
 * <p>与读取侧同一个理由刻意不用 org.json：单测 JVM 里的 org.json 是 android.jar 的
 * 打桩实现，一调用就抛 "not mocked"，而"写下去的 JSON 还能不能原样读回来"恰好是最
 * 该测的一条往返，挂在 org.json 上就只能整组跳过。
 *
 * <p>只负责把 Map / List / String / 数字 / 布尔 / null 编码成合法 JSON：不做业务校验，
 * 也不重排键序 —— 顺序由调用方的 LinkedHashMap 决定，这样"读进来改一节再写回去"
 * 不会把用户手改过的整个文件按字母序打乱。
 */
internal object NativeJsonWriter {

    /** 编码一个完整的 JSON 值。遇到 JSON 表达不了的 Kotlin 值抛 [IllegalArgumentException] */
    fun encode(value: Any?): String {
        val out = StringBuilder(256)
        write(out, value, 0)
        return out.toString()
    }

    private fun write(out: StringBuilder, value: Any?, depth: Int) {
        require(depth <= MAX_DEPTH) { "json too deep" }
        when (value) {
            null -> out.append("null")
            is String -> string(out, value)
            is Boolean -> out.append(if (value) "true" else "false")
            is Int, is Long, is Short, is Byte -> out.append(value.toString())
            is Double -> {
                require(value.isFinite()) { "non-finite number" }
                out.append(value.toString())
            }
            is Float -> {
                require(value.isFinite()) { "non-finite number" }
                out.append(value.toString())
            }
            is Map<*, *> -> objectValue(out, value, depth)
            is Iterable<*> -> arrayValue(out, value, depth)
            is Array<*> -> arrayValue(out, value.asList(), depth)
            else -> throw IllegalArgumentException("unsupported json value: " + value.javaClass.name)
        }
    }

    private fun objectValue(out: StringBuilder, value: Map<*, *>, depth: Int) {
        out.append('{')
        var first = true
        for ((key, entry) in value) {
            val name = key as? String
                ?: throw IllegalArgumentException("json object key must be a string")
            if (!first) out.append(',')
            first = false
            string(out, name)
            out.append(':')
            write(out, entry, depth + 1)
        }
        out.append('}')
    }

    private fun arrayValue(out: StringBuilder, value: Iterable<*>, depth: Int) {
        out.append('[')
        var first = true
        for (entry in value) {
            if (!first) out.append(',')
            first = false
            write(out, entry, depth + 1)
        }
        out.append(']')
    }

    /**
     * 字符串转义。
     *
     * <p>只转 JSON 规定必须转的那几个：引号、反斜杠与控制字符。中文与 emoji 原样写出去
     * （文件本身是 UTF-8），不转成 \uXXXX —— config.json 是给人排查用的，
     * 满屏转义序列会把"这一行到底写了什么"变得读不出来。
     */
    private fun string(out: StringBuilder, value: String) {
        out.append('"')
        for (c in value) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (c < ' ') {
                    out.append("\\u")
                    val hex = c.code.toString(16)
                    repeat(4 - hex.length) { out.append('0') }
                    out.append(hex)
                } else {
                    out.append(c)
                }
            }
        }
        out.append('"')
    }

    /** 与 [NativeJson] 的 MAX_DEPTH 对齐：写得出多深，就得读得回来 */
    private const val MAX_DEPTH = 32
}
