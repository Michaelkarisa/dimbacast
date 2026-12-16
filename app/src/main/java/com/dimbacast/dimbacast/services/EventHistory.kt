package com.dimbacast.dimbacast.services

import com.dimbacast.dimbacast.core.AppConfig
import com.dimbacast.dimbacast.models.MatchEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Ordered record of what has been logged this session. Pure storage: the rules for *undoing* each kind of
 * event live in MatchEventsService. Newest event is last internally; [recent] gives newest-first for the UI.
 */
class EventHistory {
    private val _events = MutableStateFlow<List<MatchEvent>>(emptyList())

    /** Oldest → newest. */
    val events: StateFlow<List<MatchEvent>> = _events.asStateFlow()

    val recent: List<MatchEvent> get() = _events.value.asReversed()
    val last: MatchEvent? get() = _events.value.lastOrNull()
    val length: Int get() = _events.value.size
    val isEmpty: Boolean get() = _events.value.isEmpty()

    fun byId(id: String): MatchEvent? = _events.value.firstOrNull { it.id == id }

    fun add(e: MatchEvent) {
        val next = _events.value + e
        _events.value = if (next.size > AppConfig.HISTORY_LIMIT) next.drop(1) else next
    }

    /** Replace an event in place (e.g. after an assist is attached). */
    fun replace(e: MatchEvent) {
        val i = _events.value.indexOfFirst { it.id == e.id }
        if (i == -1) return
        _events.value = _events.value.toMutableList().also { it[i] = e }
    }

    fun remove(id: String): Boolean {
        val n = _events.value.size
        _events.value = _events.value.filter { it.id != id }
        return _events.value.size != n
    }
}
