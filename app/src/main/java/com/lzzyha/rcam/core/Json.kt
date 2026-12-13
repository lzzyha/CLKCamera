package com.lzzyha.rcam.core

/**
 * Minimal JSON encoder. Only serialisation is needed on the device, so a full parser
 * is deliberately avoided to keep the dependency surface at zero.
 */
object Json {

    class RawJson(val text: String)

    fun raw(text: String): RawJson = RawJson(text)

    fun obj(vararg pairs: Pair<String, Any?>): String =
        pairs.joinToString(",", "{", "}") { (k, v) -> quote(k) + ":" + value(v) }

    fun arr(items: Iterable<Any?>): String = items.joinToString(",", "[", "]") { value(it) }

    /** Insert an already encoded array as a real JSON array (not a quoted string). */
    fun rawArr(items: Iterable<Any?>): RawJson = RawJson(arr(items))

    fun value(v: Any?): String = when (v) {
        null -> "null"
        is String -> quote(v)
        is Boolean -> v.toString()
        is Int, is Long, is Short, is Byte -> v.toString()
        is Float -> if (v.isFinite()) v.toString() else "null"
        is Double -> if (v.isFinite()) v.toString() else "null"
        is RawJson -> v.text
        is Map<*, *> -> v.entries.joinToString(",", "{", "}") {
            quote(it.key.toString()) + ":" + value(it.value)
        }
        is Iterable<*> -> arr(v)
        is Array<*> -> arr(v.toList())
        else -> quote(v.toString())
    }

    private fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch < ' ') {
                    sb.append("\\u").append(String.format("%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }
}