package com.lzzyha.rcam.core

/**
 * Very small reader for flat JSON objects (`{"a":1,"b":"x"}`), which is all the
 * node needs for request bodies. Nested values are skipped rather than parsed.
 */
object JsonParse {

    fun flatObject(text: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var i = 0
        val n = text.length
        fun skipWs() {
            while (i < n && text[i].isWhitespace()) i++
        }
        skipWs()
        if (i >= n || text[i] != '{') return result
        i++
        while (i < n) {
            skipWs()
            if (i < n && text[i] == '}') break
            if (i < n && text[i] == ',') {
                i++
                continue
            }
            if (i >= n || text[i] != '"') break
            val key = readString(text, i) ?: break
            i = key.second
            skipWs()
            if (i >= n || text[i] != ':') break
            i++
            skipWs()
            val value: String
            when {
                i < n && text[i] == '"' -> {
                    val s = readString(text, i) ?: break
                    value = s.first
                    i = s.second
                }
                i < n && text[i] == '{' -> {
                    i = skipNested(text, i, '{', '}')
                    value = ""
                }
                i < n && text[i] == '[' -> {
                    i = skipNested(text, i, '[', ']')
                    value = ""
                }
                else -> {
                    val start = i
                    while (i < n && text[i] != ',' && text[i] != '}') i++
                    value = text.substring(start, i).trim().removeSurrounding("\"")
                }
            }
            result[key.first] = value
        }
        return result
    }

    private fun readString(text: String, from: Int): Pair<String, Int>? {
        if (from >= text.length || text[from] != '"') return null
        val sb = StringBuilder()
        var i = from + 1
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\\' && i + 1 < text.length -> {
                    when (val esc = text[i + 1]) {
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            if (i + 5 < text.length) {
                                val hex = text.substring(i + 2, i + 6)
                                hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                                i += 4
                            }
                        }
                        else -> sb.append(esc)
                    }
                    i += 2
                }
                c == '"' -> return sb.toString() to (i + 1)
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        return null
    }

    private fun skipNested(text: String, from: Int, open: Char, close: Char): Int {
        var depth = 0
        var i = from
        var inString = false
        while (i < text.length) {
            val c = text[i]
            when {
                inString && c == '\\' -> i++
                c == '"' -> inString = !inString
                !inString && c == open -> depth++
                !inString && c == close -> {
                    depth--
                    if (depth == 0) return i + 1
                }
            }
            i++
        }
        return text.length
    }
}