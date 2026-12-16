package com.dimbacast.dimbacast.services

import com.dimbacast.dimbacast.models.Privileges
import com.dimbacast.dimbacast.models.Role
import com.dimbacast.dimbacast.models.UserP
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Who is in the session, who is on air, and who may do what. The one place that turns the server's user
 * list into [Capabilities], and the one place the host assigns privileges from.
 */
class RosterService(private val bus: CommandBus) {
    val gen = UserIdGenerator()

    val users = MutableStateFlow<List<UserP>>(emptyList())
    val liveUser = MutableStateFlow<UserP?>(null)
    val capabilities = MutableStateFlow(Capabilities.streamer)
    val userRole = MutableStateFlow(Role.STREAMER)

    var currentUser = ""
    var matchDate = ""
    var maxStreamers = 0

    private var serverPrivileges: Privileges? = null
    private var bootstrapPrivileges = Privileges.none()

    /**
     * TRANSITION: until the server sends this user's own privileges, the creator of the match starts with
     * every privilege. Delete once the server is the only source.
     */
    fun bootstrap(role: Role) {
        userRole.value = role
        if (role == Role.HOST) bootstrapPrivileges = Privileges.all()
    }

    fun nameFor(u: UserP): String = if (matchDate.isEmpty()) u.userId else gen.decode(u.userId, matchDate)

    /** 1-based camera number of this user in the list. */
    fun cameraNumber(userId: String): Int {
        val i = users.value.indexOfFirst { it.userId == userId }
        return if (i == -1) 0 else i + 1
    }

    val me: UserP? get() = users.value.firstOrNull { it.userId == currentUser }

    fun applyServer(list: List<UserP>, privileges: Privileges? = null) {
        liveUser.value = list.firstOrNull { it.live }
        if (privileges != null) serverPrivileges = privileges
        if (list.isNotEmpty()) users.value = list
        refresh()
    }

    fun refresh() {
        val mine = me?.privileges ?: serverPrivileges ?: bootstrapPrivileges
        // StateFlow ignores equal values and Capabilities has value equality, so the UI only
        // recomposes when what the user may do actually changes.
        capabilities.value = Capabilities.resolve(mine, currentUser, users.value)
    }

    val isOnAir: Boolean get() = liveUser.value?.userId == currentUser

    // ── Switching ──
    fun takeCamera(user: UserP) {
        if (!capabilities.value.canSwitch) return
        if (!user.live && user.connected) bus.call(mapOf("action" to "switch", "switchUserId" to user.userId))
        liveUser.value = user
    }

    // ── Delegation (host only) ──

    /** Give [userId] exactly what [preset] says. A job has one delegate, so a previous holder loses it first. */
    fun applyPreset(userId: String, preset: DelegationPreset) {
        if (!capabilities.value.canManage) return
        val caps = capabilities.value
        for (m in Module.values()) {
            val wants = preset.wants(m)
            val holder = caps.delegation.holderOf(m)
            if (wants && holder != null && holder.userId != userId) promote(holder.userId, m.set(holder.privileges, false))
        }
        val target = users.value.firstOrNull { it.userId == userId }
        val base = target?.privileges ?: Privileges.none()
        promote(userId, base.copy(cameras = preset.cameras, matchEvents = preset.matchEvents, audio = preset.audio))
    }

    fun takeBack(m: Module) {
        if (!capabilities.value.canManage) return
        val holder = capabilities.value.delegation.holderOf(m)
        if (holder != null) promote(holder.userId, m.set(holder.privileges, false))
    }

    private fun promote(userId: String, p: Privileges) =
        bus.call(mapOf("action" to "promote", "promoteUserId" to userId, "privileges" to p.toMap()))

    /** Streamers the host can hand a job to (everyone except the host). */
    val delegates: List<UserP> get() = users.value.filter { it.userId != currentUser }
}
