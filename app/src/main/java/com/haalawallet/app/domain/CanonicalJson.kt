package com.haalawallet.app.domain

/**
 * Minimal deterministic JSON serializer with sorted object keys, used for audit snapshots and
 * canonical backup payload hashing. No reflection or external serialization library required.
 */
object CanonicalJson {
    fun stringify(value: Any?): String {
        val out = StringBuilder()
        write(value, out)
        return out.toString()
    }

    private fun write(value: Any?, out: StringBuilder) {
        when (value) {
            null -> out.append("null")
            is Boolean -> out.append(if (value) "true" else "false")
            is Int, is Long, is Short, is Byte -> out.append(value.toString())
            is String -> writeString(value, out)
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (item in value) {
                    if (!first) out.append(',')
                    first = false
                    write(item, out)
                }
                out.append(']')
            }
            is Map<*, *> -> {
                out.append('{')
                val keys = value.keys.map { it as String }.sorted()
                var first = true
                for (key in keys) {
                    if (!first) out.append(',')
                    first = false
                    writeString(key, out)
                    out.append(':')
                    write(value[key], out)
                }
                out.append('}')
            }
            else -> throw IllegalArgumentException("Unsupported canonical JSON type: ${value.javaClass.name}")
        }
    }

    private fun writeString(value: String, out: StringBuilder) {
        out.append('"')
        for (char in value) {
            when (char) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (char.code < 0x20) {
                        out.append(String.format(java.util.Locale.ROOT, "\\u%04x", char.code))
                    } else {
                        out.append(char)
                    }
                }
            }
        }
        out.append('"')
    }
}
