package com.dimbacast.dimbacast.services

import android.content.Context
import com.dimbacast.dimbacast.core.App
import org.json.JSONObject
import java.time.LocalDate
import kotlin.random.Random

/**
 * Obfuscates a display name into a fixed-length 40-char user id (date-keyed shift), and back.
 * The server only ever sees the id; the camera name shown in the console is decoded locally.
 */
class UserIdGenerator {
    companion object {
        const val USER_ID_LENGTH = 40
        private const val STORAGE_KEY = "user_id_data"
        private const val PREFS = "dimbacast_prefs"

        // Some of these special characters may cause issues with file systems.
        val charMap: Map<Int, String> = buildMap {
            for (i in 0 until 26) put(i, (97 + i).toChar().toString())
            for (i in 0 until 26) put(i + 26, (65 + i).toChar().toString())
            for (i in 0 until 10) put(i + 52, (48 + i).toChar().toString())
            put(62, " "); put(63, "@"); put(64, "."); put(65, "#"); put(66, ":"); put(67, "=")
            put(68, "&"); put(69, "-"); put(70, "_"); put(71, "|")
        }
        val reverseCharMap: Map<String, Int> = charMap.entries.associate { it.value to it.key }

        /** day + month of a "yyyy-MM-dd[...]" date string; the shift applied to every character. */
        private fun offsetFor(dateString: String): Int {
            val d = LocalDate.parse(dateString.trim().take(10))
            return d.dayOfMonth + d.monthValue
        }
    }

    /** Stable per (name, date): the stored id is reused so reconnecting keeps the same camera slot. */
    fun encode(name: String, dateString: String): String {
        try {
            val prefs = App.app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val stored = prefs.getString(STORAGE_KEY, null)
            if (stored != null) {
                val data = JSONObject(stored)
                if (data.optString("name") == name && data.optString("dateTime") == dateString) {
                    return data.getString("userId")
                }
            }
            val newId = encode1(name, dateString)
            prefs.edit().putString(
                STORAGE_KEY,
                JSONObject().put("name", name).put("userId", newId).put("dateTime", dateString).toString(),
            ).apply()
            return newId
        } catch (_: Exception) {
            return encode1(name, dateString)
        }
    }

    fun encode1(name1: String, dateString: String): String {
        val name = if (name1.length > 35) name1.substring(0, 35) else name1
        val lengthStr = name.length.toString().padStart(2, '0')
        val startChar = charMap.getValue(lengthStr[0].digitToInt())
        val endChar = charMap.getValue(lengthStr[1].digitToInt())
        val encoded = encodeWithOffset(name, dateString)
        val filler = randomFiller(38 - encoded.length)
        return "$startChar${encoded + filler}$endChar"
    }

    fun decode(userId: String, dateString: String): String = try {
        if (userId.length != USER_ID_LENGTH) "?"
        else {
            val lenFirst = reverseCharMap[userId[0].toString()]
            val lenSecond = reverseCharMap[userId[USER_ID_LENGTH - 1].toString()]
            if (lenFirst == null || lenSecond == null) "?"
            else {
                val nameLength = "$lenFirst$lenSecond".toInt()
                if (nameLength > 38) "?" else decodeWithOffset(userId.substring(1, 1 + nameLength), dateString)
            }
        }
    } catch (_: Exception) { "?" }

    private fun encodeWithOffset(input: String, dateString: String): String {
        val offset = offsetFor(dateString)
        val sb = StringBuilder()
        for (c in input) {
            val index = reverseCharMap[c.toString()] ?: throw IllegalArgumentException("Unsupported character: '$c'")
            var ni = index + offset
            if (ni >= charMap.size) ni -= charMap.size
            sb.append(charMap.getValue(ni))
        }
        return sb.toString()
    }

    private fun decodeWithOffset(input: String, dateString: String): String {
        val offset = offsetFor(dateString)
        val sb = StringBuilder()
        for (c in input) {
            val index = reverseCharMap[c.toString()] ?: throw IllegalArgumentException("Unsupported character: '$c'")
            var ni = index - offset
            if (ni < 0) ni += charMap.size
            sb.append(charMap.getValue(ni))
        }
        return sb.toString()
    }

    private fun randomFiller(count: Int): String =
        (0 until maxOf(0, count)).joinToString("") { charMap.getValue(Random.nextInt(charMap.size)) }
}
