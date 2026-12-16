package com.dimbacast.dimbacast.models

import java.time.Instant

fun parseInstant(s: String?): Instant = try { Instant.parse(s) } catch (_: Exception) {
    try { java.time.OffsetDateTime.parse(s).toInstant() } catch (_: Exception) { Instant.now() }
}

data class ExtraTimeData(var sessions: Int, var startTime: Instant, var duration: Int) {
    companion object {
        fun from(m: Map<String, Any?>) = ExtraTimeData(
            sessions = m["sessions"].int(), startTime = parseInstant(m["startTime"] as? String), duration = m["duration"].int(),
        )
    }
}

data class StreamData(
    var startTime: String,
    var matchTime: String,
    var period: String,
    var homeGoal: Int?,
    var awayGoal: Int?,
    var homePossession: Int?,
) {
    companion object {
        fun fromMap(m: Map<String, Any?>) = StreamData(
            startTime = m["startTime"] as? String ?: "", matchTime = m["matchTime"] as? String ?: "",
            period = m["period"] as? String ?: "",
            homeGoal = (m["homeGoal"] as? Number)?.toInt(), awayGoal = (m["awayGoal"] as? Number)?.toInt(),
            homePossession = (m["possession"] as? Number)?.toInt(),
        )
    }
}

data class StreamMessage(
    var message: String,
    var data: StreamData,
    var command: String,
    var users: List<UserP>,
    var timestamp: Instant,
    var extraTimeData: ExtraTimeData,
    /** The receiving user's own privileges, when the server sends them. */
    var privileges: Privileges? = null,
) {
    companion object {
        fun fromMap(m: Map<String, Any?>) = StreamMessage(
            message = m["message"] as? String ?: "",
            data = StreamData.fromMap(m["data"].asMap()),
            command = m["command"] as? String ?: "",
            users = m["users"].asList().map { UserP.fromMap(it.asMap()) },
            timestamp = parseInstant(m["timestamp"] as? String),
            extraTimeData = ExtraTimeData.from(m["extraTimeData"].asMap()),
            privileges = (m["privileges"] as? Map<*, *>)?.let { Privileges.fromMap(it) },
        )
    }
}
