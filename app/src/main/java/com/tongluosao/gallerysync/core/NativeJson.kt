package com.tongluosao.gallerysync.core

/**
 * STATUS-API 报文用的最小 JSON 读取器：对象、数组、字符串、数字、布尔与 null。
 *
 * <p>刻意不用 org.json —— 单测 JVM 里的 org.json 是 android.jar 的打桩实现，调用即抛
 * "not mocked"（见既有测试约定），解析逻辑若挂在它上面就只能整组跳过。STATUS-API 的
 * 报文只有一层对象与标量，自己读一遍既能在 JVM 单测里真跑，也不受平台实现差异影响。
 *
 * <p>只负责"读成 Map / List / 标量"，不做任何业务校验；非法 JSON 抛 [Invalid]，
 * 异常信息里不带原文，避免响应体进日志。
 */
internal object NativeJson {

    /** 报文不是合法 JSON：截断、尾随垃圾、非法转义、嵌套过深等 */
    class Invalid : RuntimeException("invalid json")

    /** 读取一个完整 JSON 值；尾随非空白字符同样视为非法 */
    fun read(text: String): Any? {
        val reader = Reader(text)
        val value = reader.value()
        reader.skipSpace()
        if (!reader.atEnd()) throw Invalid()
        return value
    }

    private class Reader(private val text: String) {

        private var pos = 0

        private var depth = 0

        fun atEnd(): Boolean = pos >= text.length

        fun skipSpace() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        fun value(): Any? {
            skipSpace()
            if (atEnd()) throw Invalid()
            return when (val c = text[pos]) {
                '{' -> obj()
                '[' -> array()
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c in '0'..'9') number() else throw Invalid()
            }
        }

        private fun literal(word: String, value: Any?): Any? {
            if (!text.startsWith(word, pos)) throw Invalid()
            pos += word.length
            return value
        }

        private fun obj(): Map<String, Any?> {
            enter()
            pos++
            val out = LinkedHashMap<String, Any?>()
            skipSpace()
            if (!atEnd() && text[pos] == '}') {
                pos++
                depth--
                return out
            }
            while (true) {
                skipSpace()
                if (atEnd() || text[pos] != '"') throw Invalid()
                val key = string()
                skipSpace()
                if (atEnd() || text[pos] != ':') throw Invalid()
                pos++
                out[key] = value()
                skipSpace()
                if (atEnd()) throw Invalid()
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        depth--
                        return out
                    }
                    else -> throw Invalid()
                }
            }
        }

        private fun array(): List<Any?> {
            enter()
            pos++
            val out = ArrayList<Any?>()
            skipSpace()
            if (!atEnd() && text[pos] == ']') {
                pos++
                depth--
                return out
            }
            while (true) {
                out += value()
                skipSpace()
                if (atEnd()) throw Invalid()
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        depth--
                        return out
                    }
                    else -> throw Invalid()
                }
            }
        }

        private fun string(): String {
            pos++
            val out = StringBuilder()
            while (true) {
                if (atEnd()) throw Invalid()
                when (val c = text[pos]) {
                    '"' -> {
                        pos++
                        return out.toString()
                    }
                    '\\' -> {
                        pos++
                        out.append(escape())
                    }
                    else -> {
                        if (c.code < 0x20) throw Invalid()
                        out.append(c)
                        pos++
                    }
                }
            }
        }

        private fun escape(): Char {
            if (atEnd()) throw Invalid()
            return when (val c = text[pos++]) {
                '"' -> '"'
                '\\' -> '\\'
                '/' -> '/'
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    if (pos + 4 > text.length) throw Invalid()
                    val code = text.substring(pos, pos + 4).toIntOrNull(16) ?: throw Invalid()
                    pos += 4
                    code.toChar()
                }
                else -> throw Invalid()
            }
        }

        private fun number(): Any {
            val start = pos
            if (text[pos] == '-') pos++
            var integral = true
            while (!atEnd() && text[pos] in '0'..'9') pos++
            if (!atEnd() && text[pos] == '.') {
                integral = false
                pos++
                while (!atEnd() && text[pos] in '0'..'9') pos++
            }
            if (!atEnd() && (text[pos] == 'e' || text[pos] == 'E')) {
                integral = false
                pos++
                if (!atEnd() && (text[pos] == '+' || text[pos] == '-')) pos++
                while (!atEnd() && text[pos] in '0'..'9') pos++
            }
            val raw = text.substring(start, pos)
            if (raw.isEmpty() || raw == "-") throw Invalid()
            if (integral) raw.toLongOrNull()?.let { return it }
            return raw.toDoubleOrNull() ?: throw Invalid()
        }

        private fun enter() {
            depth++
            if (depth > MAX_DEPTH) throw Invalid()
        }
    }

    private const val MAX_DEPTH = 32
}
