package com.dimbacast.dimbacast.models

import org.json.JSONArray
import org.json.JSONObject

/** Small JSON helpers so the model layer can work on plain Maps/Lists (as the server and native bridge deliver). */
object Json {
    fun parseObject(text: String): Map<String, Any?> = try { JSONObject(text).toMap() } catch (_: Exception) { emptyMap() }

    fun parseAny(text: String): Any? = try {
        val t = text.trim()
        if (t.startsWith("[")) JSONArray(t).toList() else JSONObject(t).toMap()
    } catch (_: Exception) { null }

    fun JSONObject.toMap(): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for (k in keys()) out[k] = unwrap(opt(k))
        return out
    }

    fun JSONArray.toList(): List<Any?> = (0 until length()).map { unwrap(opt(it)) }

    private fun unwrap(v: Any?): Any? = when (v) {
        JSONObject.NULL, null -> null
        is JSONObject -> v.toMap()
        is JSONArray -> v.toList()
        else -> v
    }

    fun toJson(v: Any?): Any? = when (v) {
        null -> JSONObject.NULL
        is Map<*, *> -> JSONObject().also { o -> v.forEach { (k, x) -> o.put(k.toString(), toJson(x)) } }
        is Iterable<*> -> JSONArray().also { a -> v.forEach { a.put(toJson(it)) } }
        else -> v
    }

    fun encode(map: Map<String, Any?>): String = (toJson(map) as JSONObject).toString()
}

@Suppress("UNCHECKED_CAST")
fun Any?.asMap(): Map<String, Any?> = (this as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value } ?: emptyMap()
fun Any?.asList(): List<Any?> = (this as? List<*>) ?: emptyList()
fun Any?.str(default: String = ""): String = this?.toString() ?: default
fun Any?.int(default: Int = 0): Int = (this as? Number)?.toInt() ?: default
