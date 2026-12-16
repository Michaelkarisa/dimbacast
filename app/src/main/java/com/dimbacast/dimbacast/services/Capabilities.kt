package com.dimbacast.dimbacast.services

import com.dimbacast.dimbacast.core.AppConfig
import com.dimbacast.dimbacast.models.Privileges
import com.dimbacast.dimbacast.models.UserP

/** A job the host can hand to a streamer. Only these three are delegable. */
enum class Module(val label: String, val delegatedLabel: String) {
    CAMERAS("Camera switching", "Camera switching is with"),
    MATCH_EVENTS("Match events", "Match events are with"),
    AUDIO("Commentary", "Commentary is with");

    fun of(p: Privileges): Boolean = when (this) {
        CAMERAS -> p.cameras
        MATCH_EVENTS -> p.matchEvents
        AUDIO -> p.audio
    }

    fun set(p: Privileges, on: Boolean): Privileges = when (this) {
        CAMERAS -> p.copy(cameras = on)
        MATCH_EVENTS -> p.copy(matchEvents = on)
        AUDIO -> p.copy(audio = on)
    }
}

/** Which of the delegable jobs a streamer is given (any combination). */
data class DelegationPreset(val cameras: Boolean = false, val matchEvents: Boolean = false, val audio: Boolean = false) {
    fun wants(m: Module): Boolean = when (m) {
        Module.CAMERAS -> cameras
        Module.MATCH_EVENTS -> matchEvents
        Module.AUDIO -> audio
    }

    fun toggled(m: Module): DelegationPreset = when (m) {
        Module.CAMERAS -> copy(cameras = !cameras)
        Module.MATCH_EVENTS -> copy(matchEvents = !matchEvents)
        Module.AUDIO -> copy(audio = !audio)
    }

    val label: String
        get() {
            val parts = Module.values().filter { wants(it) }.map { if (it == Module.CAMERAS) "Cam switching" else it.label }
            return if (parts.isEmpty()) "No privileges" else parts.joinToString(" + ")
        }

    companion object {
        val NONE = DelegationPreset()
        fun of(p: Privileges) = DelegationPreset(p.cameras, p.matchEvents, p.audio)
    }
}

/** Who else currently holds each delegable job, from the host's point of view. */
class Delegation(val holders: Map<Module, UserP> = emptyMap()) {
    fun holderOf(m: Module): UserP? = holders[m]
    fun isDelegated(m: Module): Boolean = holders.containsKey(m)

    companion object {
        val NONE = Delegation()

        fun fromUsers(users: List<UserP>, excludeUserId: String): Delegation {
            val map = linkedMapOf<Module, UserP>()
            for (u in users) {
                if (u.userId == excludeUserId) continue
                for (m in Module.values()) if (m.of(u.privileges) && !map.containsKey(m)) map[m] = u
            }
            return Delegation(map)
        }
    }
}

/**
 * What the current user may do. Decided only by [Privileges]; the role a user signed up with is never
 * consulted. A host who has handed a job away stops seeing its controls and sees "Take back" instead.
 */
class Capabilities(val mine: Privileges, val delegation: Delegation) {
    /** True for the host (the only user holding `manage`). */
    val canManage: Boolean get() = mine.manage

    private fun holds(m: Module) = m.of(mine) && !(canManage && delegation.isDelegated(m))

    val canSwitch: Boolean get() = holds(Module.CAMERAS)
    val canLogEvents: Boolean get() = holds(Module.MATCH_EVENTS)
    val canLogGoals: Boolean get() = canLogEvents && (canManage || AppConfig.DELEGATE_CAN_LOG_GOALS)

    // Host-only jobs: a streamer can never be given them, even if the server sends the flag.
    val canRunClock: Boolean get() = canManage
    val canShowGraphics: Boolean get() = canManage
    val canRunSession: Boolean get() = canManage

    /**
     * This phone is the commentary microphone: a non-host streamer holding the audio job. The host's own
     * phone keeps the normal rule (its microphone goes out with its camera) unless the job is delegated away.
     */
    val isCommentaryMic: Boolean get() = !canManage && mine.audio

    /** Console for anyone holding a job; the plain streamer view otherwise. */
    val showsConsole: Boolean get() = canManage || mine.cameras || mine.matchEvents || mine.audio

    fun canTakeBack(m: Module) = canManage && delegation.isDelegated(m)

    override fun equals(other: Any?): Boolean {
        if (other !is Capabilities || other.mine != mine) return false
        return Module.values().all { other.delegation.holderOf(it)?.userId == delegation.holderOf(it)?.userId }
    }

    override fun hashCode(): Int =
        31 * mine.hashCode() + Module.values().joinToString(",") { delegation.holderOf(it)?.userId ?: "" }.hashCode()

    companion object {
        val streamer = Capabilities(Privileges.none(), Delegation.NONE)

        fun resolve(mine: Privileges, currentUser: String, users: List<UserP>) = Capabilities(
            mine, if (mine.manage) Delegation.fromUsers(users, currentUser) else Delegation.NONE,
        )
    }
}
