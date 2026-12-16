package com.dimbacast.dimbacast.models

enum class Role { HOST, STREAMER, SECONDARY }

/** Minutes per half, by sport. */
val sessionDuration: Map<String, Int> = mapOf("Football" to 45)

data class Privileges(
    /** switching, replays — everything associated with cameras. */
    val cameras: Boolean = false,
    /** goals, subs, cards, fouls, offside, possession … */
    val matchEvents: Boolean = false,
    /** pause / resume, phase changes, extra time. */
    val matchClock: Boolean = false,
    /** show lineup and performance graphics on air. */
    val graphics: Boolean = false,
    /** go live and stop the stream session. */
    val session: Boolean = false,
    /** promote, delegate and take back. The host has this. */
    val manage: Boolean = false,
    /** commentary: this phone's microphone is the programme audio. */
    val audio: Boolean = false,
) {
    /** True when the user holds any job at all (decides console vs plain layout). */
    val any: Boolean get() = cameras || matchEvents || matchClock || graphics || session || manage || audio

    fun toMap(): Map<String, Any> = mapOf(
        "cameras" to cameras, "matchEvents" to matchEvents, "matchClock" to matchClock,
        "graphics" to graphics, "session" to session, "manage" to manage, "audio" to audio,
    )

    companion object {
        fun none() = Privileges()

        /** Only these three jobs are delegable: cameras, match events, commentary audio. */
        fun delegate(cameras: Boolean = false, matchEvents: Boolean = false, audio: Boolean = false) =
            Privileges(cameras = cameras, matchEvents = matchEvents, audio = audio)

        fun all() = Privileges(true, true, true, true, true, true, true)

        fun fromMap(m: Map<*, *>?): Privileges {
            fun b(k: String) = m?.get(k) as? Boolean ?: false
            return Privileges(b("cameras"), b("matchEvents"), b("matchClock"), b("graphics"), b("session"), b("manage"), b("audio"))
        }
    }
}

data class UserP(
    var live: Boolean,
    var connected: Boolean,
    var userId: String,
    var ip: String,
    var privileges: Privileges,
    /** Commentary microphone muted by its holder. Relayed by the server in the users list. */
    var audioMuted: Boolean = false,
) {
    fun toMap(): Map<String, Any> = mapOf(
        "connected" to connected, "live" to live, "userId" to userId, "privileges" to privileges.toMap(), "audioMuted" to audioMuted,
    )

    companion object {
        /** The server sometimes sends 0/1 ints or strings instead of bools. */
        fun parseBool(v: Any?): Boolean = when (v) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> v.equals("true", true) || v == "1"
            else -> false
        }

        fun fromMap(m: Map<*, *>): UserP = UserP(
            connected = parseBool(m["connected"]),
            live = parseBool(m["live"]),
            userId = m["userId"] as? String ?: "",
            ip = m["ip"] as? String ?: "",
            privileges = Privileges.fromMap(m["privileges"] as? Map<*, *>),
            audioMuted = parseBool(m["audioMuted"]),
        )
    }
}
