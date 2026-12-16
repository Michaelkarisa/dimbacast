package com.dimbacast.dimbacast.ui.setup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dimbacast.dimbacast.api.Api
import com.dimbacast.dimbacast.core.App
import com.dimbacast.dimbacast.core.AppConfig
import com.dimbacast.dimbacast.models.MatchData
import com.dimbacast.dimbacast.models.Role
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Everything a streaming session needs, produced by the setup screen. */
data class StreamParams(
    val role: Role,
    val rtmpUrls: Map<String, Any?>,
    val matchData: MatchData,
    /** The other club's match record. Optional: a club without an account has none. */
    val otherMatchData: MatchData?,
    val username: String,
    val quality: Int,
    /** True when this session is shared with another club's stream (with or without a match record for it). */
    val shared: Boolean = false,
)

/** Setup form state: role, match search (debounced), platforms, quality recommendation. */
class SetupViewModel : ViewModel() {
    var role by mutableStateOf(Role.STREAMER)
    var matchId by mutableStateOf("")
    var username by mutableStateOf("")
    var matchData by mutableStateOf<MatchData?>(null)
    var otherMatchData by mutableStateOf<MatchData?>(null)
    var otherMatchId by mutableStateOf("")
    var isLoading by mutableStateOf(false)
    var error by mutableStateOf("")
    var isOtherLoading by mutableStateOf(false)
    var otherError by mutableStateOf("")

    var share by mutableStateOf(false)
    var facebookEnabled by mutableStateOf(false)
    var youtubeEnabled by mutableStateOf(false)
    var facebookKey by mutableStateOf("")
    var youtubeKey by mutableStateOf("")
    var otherFacebookKey by mutableStateOf("")
    var otherYoutubeKey by mutableStateOf("")

    var permissionError by mutableStateOf("")
    var deviceCaps by mutableStateOf<Map<String, Any?>>(emptyMap())
    var qualities = mutableStateListOf<Int>()
    var recommendedQuality by mutableIntStateOf(480)
    var quality by mutableIntStateOf(480)
    var prewarmed = false
    var warning by mutableStateOf<String?>(null)
    var capsChecked = false

    private var matchJob: Job? = null
    private var otherJob: Job? = null
    private var matchGen = 0
    private var otherGen = 0

    // ── Match search: debounced so one intended search is one request, with a generation counter so a slow
    // response to an earlier keystroke can never overwrite a newer one. ──
    fun onMatchIdChanged(v: String) {
        matchId = v
        matchJob?.cancel()
        if (v.trim().length <= 3) { matchData = null; error = ""; isLoading = false; return }
        isLoading = true
        matchJob = viewModelScope.launch { delay(DEBOUNCE_MS); searchMatch(v.trim()) }
    }

    private suspend fun searchMatch(query: String) {
        val gen = ++matchGen
        isLoading = true; error = ""
        try {
            val result = Api.getMatchById(query)
            if (gen != matchGen) return
            if (result == null) { error = "Match not found"; isLoading = false; matchData = null }
            else {
                quality = result.quality
                if (role == Role.STREAMER) prewarm(recommendedQuality)
                error = ""; isLoading = false; matchData = result
            }
        } catch (e: Exception) {
            if (gen != matchGen) return
            isLoading = false; matchData = null; error = "Error fetching match: ${e.message}"
        }
    }

    fun onOtherMatchIdChanged(v: String) {
        otherMatchId = v
        otherJob?.cancel()
        if (v.trim().length <= 3) { otherMatchData = null; otherError = ""; isOtherLoading = false; return }
        isOtherLoading = true
        otherJob = viewModelScope.launch {
            delay(DEBOUNCE_MS)
            val gen = ++otherGen
            isOtherLoading = true; otherError = ""
            try {
                val result = Api.getMatchById(v.trim())
                if (gen != otherGen) return@launch
                if (result == null) { otherError = "Match not found. You can still continue without it."; isOtherLoading = false; otherMatchData = null }
                else { otherError = ""; isOtherLoading = false; otherMatchData = result }
            } catch (e: Exception) {
                if (gen != otherGen) return@launch
                isOtherLoading = false; otherMatchData = null; otherError = "Could not check this match ID. You can still continue without it."
            }
        }
    }

    // ── Quality ──
    fun pickQuality(q: Int) {
        if (quality == q || matchData == null || q > recommendedQuality) return
        quality = q
        prewarmed = false
        prewarm(q)
    }

    fun prewarm(q: Int) {
        try {
            App.bridge.prewarm(Api.quality()[q], AppConfig.debug)
            prewarmed = true
        } catch (_: Exception) { /* ignore prewarm errors */ }
    }

    /** Benchmarks the device and decides which resolutions are offered. */
    fun checkCapabilities() {
        if (capsChecked) return
        capsChecked = true
        viewModelScope.launch {
            val caps = App.bridge.capabilities(benchmark = true)
            val ram = (caps["ram"] as? Number)?.toDouble() ?: 0.0
            @Suppress("UNCHECKED_CAST")
            val bench = (caps["cpuBenchmarkMs"] as? Map<String, Any?>) ?: emptyMap()
            val singleMs = (bench["memory1080p_SingleMs"] as? Number)?.toDouble()
            val perFrame = (bench["memory1080p_PerFrameMs"] as? Number)?.toDouble() ?: (singleMs?.let { it / 30.0 } ?: 999.0)
            val speedup = ((bench["memorySpeedup"] as? Number)?.toDouble() ?: 1.0).coerceIn(1.0, 8.0) // ignore sub-1.0 noise

            val rec: Int; val qs: List<Int>
            when {
                ram < 2.0 -> { rec = 480; qs = listOf(480) }
                singleMs == null -> {                    // benchmark failed → clock fallback
                    val mhz = (caps["cpuMaxFreqMhz"] as? Number)?.toInt() ?: 0
                    rec = if (mhz >= 2500) 1080 else 720
                    qs = if (rec == 1080) listOf(480, 720, 1080) else listOf(480, 720)
                }
                // PRIMARY decision = per-frame CPU memory cost (ms/frame).
                perFrame < 2.5 && ram >= 6 && speedup > 3.0 -> { rec = 2160; qs = listOf(720, 1080, 1440, 2160) }
                perFrame < 4.5 && ram >= 4 && speedup > 2.0 -> { rec = 1440; qs = listOf(480, 720, 1080, 1440) }
                perFrame < 7.5 && ram >= 3 -> { rec = 1080; qs = listOf(480, 720, 1080) }
                perFrame < 12.0 -> { rec = 720; qs = listOf(480, 720) }
                else -> { rec = 480; qs = listOf(480) }
            }
            qualities.clear(); qualities.addAll(qs)
            recommendedQuality = rec
            quality = rec
            deviceCaps = caps
            if (ram < 3.0 || perFrame > 10.0) {
                warning = "RAM or memory bandwidth is marginal for high-res encoding — higher resolutions may drop frames or throttle."
            }
        }
    }

    // ── Streaming URLs ──
    private fun streamUrl(platform: String, key: String) = when (platform.lowercase()) {
        "youtube" -> "rtmp://a.rtmp.youtube.com/live2/$key"
        "facebook" -> "rtmps://live-api-s.facebook.com:443/rtmp/$key"
        else -> ""
    }

    /**
     * Stream keys are credentials. They live only in memory here (never written to disk, never saved for next
     * time, never put in saved state) and are wiped as soon as a stream ends.
     */
    fun clearSecrets() {
        facebookKey = ""; youtubeKey = ""; otherFacebookKey = ""; otherYoutubeKey = ""
    }

    val canProceed: Boolean get() = username.isNotEmpty() && matchData != null

    /** Validates the host form. Returns an error message, or null when it is fine to go live. */
    fun validateHost(): String? = when {
        !facebookEnabled && !youtubeEnabled -> "Please select at least one streaming platform"
        facebookEnabled && facebookKey.isEmpty() -> "Please enter your Facebook stream key"
        youtubeEnabled && youtubeKey.isEmpty() -> "Please enter your YouTube stream key"
        // The other club's match ID is optional (a club trying the tool may have no account or match yet).
        // Their stream key is what makes the shared session work, so that is the one thing required.
        share && facebookEnabled && otherFacebookKey.isBlank() -> "Please enter the other team's Facebook stream key"
        share && youtubeEnabled && otherYoutubeKey.isBlank() -> "Please enter the other team's YouTube stream key"
        // The other match ID never blocks going live: if it is empty, still loading or not found, the session
        // simply starts without that match record.
        else -> null
    }

    fun buildParams(): StreamParams {
        val md = matchData!!
        if (role != Role.HOST) return StreamParams(role, emptyMap(), md, null, username, quality, shared = false)
        val urls = buildList {
            if (facebookEnabled) add(streamUrl("facebook", facebookKey))
            if (youtubeEnabled) add(streamUrl("youtube", youtubeKey))
            if (share && otherFacebookKey.isNotEmpty()) add(streamUrl("facebook", otherFacebookKey))
            if (share && otherYoutubeKey.isNotEmpty()) add(streamUrl("youtube", otherYoutubeKey))
        }
        val rtmp = mapOf(
            "urls" to urls,
            "owner" to mapOf("facebook" to mapOf("streamkey" to facebookKey), "youtube" to mapOf("streamkey" to youtubeKey)),
            "guest" to mapOf("facebook" to mapOf("streamkey" to otherFacebookKey), "youtube" to mapOf("streamkey" to otherYoutubeKey)),
        )
        // Only a shared session carries the second match through.
        return StreamParams(role, rtmp, md, if (share) otherMatchData else null, username, quality, shared = share)
    }

    companion object { private const val DEBOUNCE_MS = 450L }
}
