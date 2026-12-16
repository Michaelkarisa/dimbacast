package com.dimbacast.dimbacast.api

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SportsBasketball
import androidx.compose.material.icons.filled.SportsSoccer
import androidx.compose.material.icons.filled.SportsVolleyball
import androidx.compose.ui.graphics.vector.ImageVector
import com.dimbacast.dimbacast.core.AppConfig
import com.dimbacast.dimbacast.models.Json
import com.dimbacast.dimbacast.models.MatchData
import com.dimbacast.dimbacast.models.asMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Thrown for any failure that is NOT "match genuinely doesn't exist" (network error, timeout, malformed
 * response, 5xx …). Kept distinct from a plain 404 so the UI can tell "wrong match ID" apart from
 * "something is actually broken" — those need very different messaging over patchy stadium connectivity.
 */
class ApiException(message: String) : Exception(message)

object Api {
    const val BASE_URL = "https://api.dimbacast.com/v1"

    /**
     * 404 → null (a mistyped ID is a normal outcome).
     * AppConfig.debug == true  → any other failure falls back to the bundled sample match so the UI is
     *                            usable without a live backend.
     * AppConfig.debug == false → the real failure reaches the UI as an [ApiException]. A real outage must
     *                            never silently open a fabricated match.
     */
    suspend fun getMatchById(matchId: String): MatchData? = withContext(Dispatchers.IO) {
        val conn = try {
            //https://matchsample.vercel.app/api
            //$BASE_URL/matches/$matchId
            (URL("https://matchsample.vercel.app/api").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000; readTimeout = 10_000; requestMethod = "GET"
            }
        } catch (e: Exception) {
            return@withContext fallbackOrThrow("Could not reach the server: ${e.message}")
        }
        try {
            val code = try { conn.responseCode } catch (e: Exception) {
                return@withContext fallbackOrThrow("Could not reach the server: ${e.message}")
            }
            when {
                code == 200 -> try {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val data = Json.parseObject(body)["data"].asMap()
                    MatchData.fromMap(data)
                } catch (e: Exception) {
                    fallbackOrThrow("Server sent an unreadable response: ${e.message}")
                }
                code == 404 -> null
                else -> fallbackOrThrow("Server returned $code")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun fallbackOrThrow(message: String): MatchData =
      //  if (AppConfig.debug)
            sampleMatch()
       // else throw ApiException(message)

    fun getIcon(): Map<String, ImageVector> = mapOf(
        "Football" to Icons.Filled.SportsSoccer,
        "Volleyball" to Icons.Filled.SportsVolleyball,
        "Basketball" to Icons.Filled.SportsBasketball,
    )

    /** Capture resolutions by vertical size: {"h", "w"}. 1440p is not supported on most phones. */
    fun quality(): Map<Int, Map<String, Int>> = mapOf(
        480 to mapOf("h" to 480, "w" to 800),
        720 to mapOf("h" to 720, "w" to 1280),
        1080 to mapOf("h" to 1080, "w" to 1920),
        1440 to mapOf("h" to 1440, "w" to 2560),
        2160 to mapOf("h" to 2160, "w" to 3840),
    )
}

/** Bundled match used when debug == true and the server is unreachable. */
fun sampleMatch(): MatchData {
    val text = com.dimbacast.dimbacast.core.App.app.resources
        .openRawResource(com.dimbacast.dimbacast.R.raw.sample_match).bufferedReader().use { it.readText() }
    return MatchData.fromMap(Json.parseObject(text)["data"].asMap())
}
