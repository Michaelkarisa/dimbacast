package com.dimbacast.dimbacast.services

import com.dimbacast.dimbacast.api.Api
import com.dimbacast.dimbacast.core.App
import com.dimbacast.dimbacast.core.AppConfig
import com.dimbacast.dimbacast.models.MatchData
import com.dimbacast.dimbacast.models.Privileges
import com.dimbacast.dimbacast.models.Role
import com.dimbacast.dimbacast.models.StreamMessage
import com.dimbacast.dimbacast.models.UserP
import com.dimbacast.dimbacast.sports.SportRegistry
import com.dimbacast.dimbacast.sports.SportRules
import com.dimbacast.dimbacast.stream.AudioRole
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import com.dimbacast.dimbacast.core.AppToast
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Wires the focused services together for one streaming session and owns the native subscriptions.
 * It contains no UI: screens read the small services (camera, match, roster, …) they need.
 */
class StreamingService(
    val matchData: MatchData,
    val otherMatchData: MatchData?,
    val rtmpUrls: Map<String, Any?>,
    val username: String,
    val quality: Int,
    val role: Role,
    /** Shared with another club's stream. They may have no match record, so [otherMatchData] can be null. */
    val shared: Boolean = otherMatchData != null,
) {
    companion object {
        const val SERVER_IP =   "10.228.178.213"//"stream.dimbacast.com"
        const val VIDEO_PORT = 5001
        const val AUDIO_PORT = 5002
        const val COMM_PORT = 5000
        const val TEST_PORT = 5003
    }

    val rules: SportRules = SportRegistry.of(matchData.type)

    val bus: CommandBus = CommandBus(userId = { roster.currentUser }, matchId = { matchData.id })

    val camera: CameraService = CameraService()
    val replays: ReplayService = ReplayService()
    val device: DeviceStats = DeviceStats()
    val encoder: EncoderStats = EncoderStats()
    val roster: RosterService = RosterService(bus)
    val match: MatchService = MatchService(bus) { roster.capabilities.value }
    val lineup: LineupController = LineupController(rules, matchData.homeTeam, matchData.awayTeam)
    val history: EventHistory = EventHistory()
    val events: MatchEventsService = MatchEventsService(bus, match, lineup, history, rules) { roster.currentUser }
    val saved: SavedEventsService = SavedEventsService()

    val isLive = MutableStateFlow(false)

    /** Commentary microphone muted by its holder (a commentator can pause between passages of play). */
    val micMuted = MutableStateFlow(false)
    val lineupActive = MutableStateFlow(false)
    val performActive = MutableStateFlow(false)
    val deviceCaps = MutableStateFlow<Map<String, Any?>>(emptyMap())

    private val jobs = mutableListOf<Job>()
    private var network: NetworkProvider? = null
    private var nativeStopped = false

    val caps: Capabilities get() = roster.capabilities.value
    /**
     * Camera slots across the session. When the other club has no match record its camera count is unknown,
     * so no limit is applied locally and the server decides how many cameras may join.
     */
    val cameraSlots: Int get() = if (shared && otherMatchData == null) Int.MAX_VALUE else matchData.camera + (otherMatchData?.camera ?: 0)

    /** True while the number of cameras is not known locally. */
    val cameraSlotsUnknown: Boolean get() = shared && otherMatchData == null

    /**
     * True when the host shared this session with a second match in setup ("Share Stream Session").
     * Only the session owner has [otherMatchData]; a camera that merely joins the session does not.
     */
    val isSharing: Boolean get() = shared

    /** "Home vs Away" of the other match, for the indicator's tooltip and dialog. */
    val sharedWithLabel: String
        get() {
            val m = otherMatchData ?: return "another club"
            val home = m.homeTeam.displayName.ifEmpty { m.homeTeam.name }
            val away = m.awayTeam.displayName.ifEmpty { m.awayTeam.name }
            return "$home vs $away"
        }

    // ── Start-up ──

    suspend fun initialize(network: NetworkProvider, onCameraReady: () -> Unit) {
        match.init(matchData)
        // Clips saved because ANOTHER camera's user tapped Save (the server echo) get the same readable name.
        App.bridge.eventLabelProvider = { eventFileLabel() }
        roster.matchDate = matchData.date
        roster.maxStreamers = cameraSlots
        roster.bootstrap(role)
        roster.currentUser = roster.gen.encode(username, matchData.date)

        device.start()
        this.network = network
        network.initializeConnectivity()
        jobs += App.scope.launch { network.state.collect { device.setNetwork(it.type) } }

        if (AppConfig.debug) seedDebugUsers()
        roster.refresh()
        camera.onReady = onCameraReady
        saved.refresh()
        jobs += App.scope.launch {
            var prev = encoder.eventSaved.value
            encoder.eventSaved.collect { now -> if (prev && !now) saved.refresh(); prev = now }
        }
        // Host only: say so when the commentator mutes, unmutes, drops off or comes back.
        jobs += App.scope.launch {
            roster.users.map { users -> commentatorState(users) }.distinctUntilChanged().drop(1).collect { state ->
                if (!roster.capabilities.value.canManage || state == null) return@collect
                AppToast.show(when (state) {
                    CommentaryState.MUTED -> "Commentary muted"
                    CommentaryState.LIVE -> "Commentary is live"
                    CommentaryState.OFFLINE -> "Commentator disconnected"
                })
            }
        }
        // Audio routing: who may send audio follows the delegation state (see computeAudioRole).
        jobs += App.scope.launch {
            combine(roster.capabilities, roster.users, micMuted) { _, _, _ -> computeAudioRole() }.collect { App.bridge.setAudioRole(it) }
        }
        startNative()
    }

    /**
     * - A non-host streamer holding Commentary is the commentary microphone: sends continuously (unless muted).
     * - While a streamer commentates, every other phone sends no audio at all, so the host's and the cameras'
     *   microphones never mix into the programme and upload bandwidth is saved.
     * - With no commentator, audio is the on-air camera's microphone, as before.
     */
    private fun computeAudioRole(): AudioRole {
        val caps = roster.capabilities.value
        if (caps.isCommentaryMic) return if (micMuted.value) AudioRole.DO_NOT_SEND else AudioRole.SEND_ALWAYS
        val someoneElseCommentates = roster.users.value.any { it.userId != roster.currentUser && it.privileges.audio && !it.privileges.manage }
        return if (someoneElseCommentates) AudioRole.DO_NOT_SEND else AudioRole.FOLLOW_LIVE
    }

    enum class CommentaryState { LIVE, MUTED, OFFLINE }

    /** State of the delegated commentary microphone, or null when nobody holds the job. */
    private fun commentatorState(users: List<UserP>): CommentaryState? {
        val c = users.firstOrNull { it.userId != roster.currentUser && it.privileges.audio && !it.privileges.manage } ?: return null
        return when {
            !c.connected -> CommentaryState.OFFLINE
            c.audioMuted -> CommentaryState.MUTED
            else -> CommentaryState.LIVE
        }
    }

    fun toggleMic() {
        micMuted.value = !micMuted.value
        // The server relays this as `audioMuted` on this user in the users list, so the host sees it.
        bus.call(mapOf("action" to "commentary", "data" to mapOf("muted" to micMuted.value)))
    }

    private fun seedDebugUsers() {
        val ids = List(5) { i -> roster.gen.encode1(username + i, matchData.date) }
        val list = listOf(
            UserP(
                live = true, connected = true, userId = roster.currentUser, ip = "",
                privileges = if (role == Role.HOST) Privileges(cameras = true, matchClock = true, graphics = true, manage = true, session = true) else Privileges(audio = true),
            )
        ) + ids.mapIndexed { i, id -> UserP(live = false, connected = true, userId = id, ip = "", privileges =if(i==1) Privileges(matchEvents = true) else Privileges.none()) }
        roster.users.value = list.take(cameraSlots)
    }

    private suspend fun startNative() {
        try {
            camera.start(
                mapOf(
                    "matchId" to matchData.id, "ip" to SERVER_IP, "vPort" to VIDEO_PORT, "aPort" to AUDIO_PORT,
                    "tPort" to TEST_PORT, "quality" to (Api.quality()[quality] ?: Api.quality().getValue(480)),
                    "debug" to AppConfig.debug,
                )
            )

            jobs += App.scope.launch {
                App.bridge.data.collect { data ->
                    try {
                        encoder.apply(data)
                        // 'alive' = the encoder can go live; the same flag the server's start/stop
                        // confirmations drive, so the START control follows both.
                        if (data.containsKey("alive")) match.canStart.value = encoder.canStart.value
                        deviceCaps.value = App.bridge.capabilities()
                    } catch (_: Exception) {}
                }
            }
            jobs += App.scope.launch { App.bridge.logs.collect { } }
            jobs += App.scope.launch {
                App.bridge.commands.collect { raw -> try { onServerMessage(raw) } catch (_: Exception) {} }
            }

            App.bridge.initialiseCommand(SERVER_IP, COMM_PORT)

            bus.call(
                mapOf(
                    "action" to "register",
                    "camera" to if (matchData.camera == 0) 1 else matchData.camera,
                    "role" to roster.userRole.value.name.lowercase(),
                    "data" to if (role == Role.HOST || role == Role.SECONDARY) mapOf(
                        "format" to "h264", "period" to match.period.value, "bitrate" to encoder.selectedBitrate.value,
                        "urls" to rtmpUrls, "quality" to quality, "matchData" to matchData.toMap(),
                        "otherMatchData" to (otherMatchData?.toMap() ?: emptyMap<String, Any?>()),
                        "shared" to shared,
                    ) else emptyMap<String, Any?>(),
                )
            )
        } catch (e: Exception) {
            // The console stays usable; the error is surfaced through the command log in debug.
            if (AppConfig.debug) bus.call(mapOf("action" to "client_error", "error" to "$e"))
        }
    }

    // ── Server messages ──

    private fun onServerMessage(raw: Map<String, Any?>) {
        val message = StreamMessage.fromMap(raw)
        roster.applyServer(message.users.take(cameraSlots), message.privileges)
        isLive.value = roster.isOnAir
        if (message.command == "secondary") {
            roster.userRole.value = Role.SECONDARY
            roster.refresh()
        }
        match.apply(message)
        if (message.command == "start") match.canStart.value = true
    }

    // ── Session (host only) ──

    suspend fun startStreaming() {
        match.canStart.value = false
        bus.call(mapOf("action" to "start", "data" to mapOf("period" to match.period.value)))
        delay(100)
        isLive.value = true
        if (caps.mine.session) camera.setLive(true)
    }

    fun stopStreaming() {
        isLive.value = false
        match.canStart.value = false
        if (caps.mine.session) bus.call(mapOf("action" to "stop"))
    }

    fun toggleSession() {
        if (!caps.canRunSession) return
        if (match.sessionRunning) stopStreaming() else App.scope.launch { startStreaming() }
    }

    /** Put the lineup graphic on air for 30 s. */
    fun showLineupGraphic() {
        if (!caps.canShowGraphics || lineupActive.value || performActive.value) return
        bus.call(mapOf("action" to "lineup"))
        lineupActive.value = true
        App.scope.launch { delay(30_000); lineupActive.value = false }
    }

    /** Put the match-performance graphic on air for 10 s. */
    fun showPerformanceGraphic() {
        if (!caps.canShowGraphics || lineupActive.value || performActive.value) return
        bus.call(mapOf("action" to "match", "data" to mapOf("command" to "perform", "period" to match.period.value)))
        performActive.value = true
        App.scope.launch { delay(10_000); performActive.value = false }
    }

    // ── Camera-adjacent actions ──

    /** Ask the server to save the last seconds on every camera. */
    fun saveEvent() {
        if (encoder.eventSaved.value) return // already saving
        encoder.eventSaved.value = true
        // Optimistic: save the clip on this phone FIRST, then tell the server. The local copy never depends
        // on the network, so it exists even during a poor connection or an outage.
        App.bridge.saveEventNow(eventFileLabel())
        bus.call(mapOf("action" to "saveEvent"))
        // The native side clears this when the clip is written. If it never answers (encoder idle), do not
        // leave the button stuck on "Saving" for the rest of the match.
        App.scope.launch {
            delay(8_000)
            if (encoder.eventSaved.value) { encoder.eventSaved.value = false; saved.refresh() }
        }
    }

    fun requestReplay(userId: String) {
        if (!caps.canSwitch) return
        bus.call(mapOf("action" to "replay", "replayUserId" to userId))
        replays.startFor(userId)
    }

    fun cancelReplay(userId: String) {
        if (!caps.canSwitch) return
        bus.call(mapOf("action" to "stop_replay", "replayUserId" to userId))
        replays.stopFor(userId)
    }

    /**
     * Readable name for a saved clip, e.g. "Kakamega-Homeboyz_vs_Ulinzi-Stars_53min_Cam2_2026-12-15_16-32-10".
     * Teams, match minute, this camera's number and the phone's local time, so a broadcaster who receives the
     * file knows what it is without opening it.
     */
    fun eventFileLabel(): String {
        fun slug(s: String) = s.trim().map { if (it.isWhitespace()) '-' else it }
            .filter { it.isLetterOrDigit() || it == '-' }.joinToString("").take(18).trim('-')
        val teams = "${slug(lineup.home.shortLabel).ifEmpty { "Home" }}_vs_${slug(lineup.away.shortLabel).ifEmpty { "Away" }}"
        val minute = if (match.period.value.isEmpty()) "prematch" else "${match.minute}min"
        val cam = roster.cameraNumber(roster.currentUser).let { if (it > 0) "Cam$it" else "" }
        val time = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", java.util.Locale.US).format(java.util.Date())
        return listOf(teams, minute, cam, time).filter { it.isNotEmpty() }.joinToString("_")
    }

    // ── Tear-down ──

    /** Stops the native side. Await before leaving the screen. */
    suspend fun stopNative() {
        if (nativeStopped) return
        nativeStopped = true
        App.bridge.eventLabelProvider = null
        camera.stop()
        device.stop()
        jobs.forEach { it.cancel() }
        jobs.clear()
        network?.dispose()
    }

    /** Clean-up that is safe from a composable's dispose. */
    fun disposeLocal() {
        camera.dispose()
        replays.dispose()
        match.dispose()
    }
}
