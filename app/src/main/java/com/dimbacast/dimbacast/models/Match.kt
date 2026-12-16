package com.dimbacast.dimbacast.models

data class League(val id: String, val name: String, val url: String, val animationUrl: String) {
    fun toMap() = mapOf("id" to id, "name" to name, "url" to url, "animation_url" to animationUrl)
    companion object {
        fun fromMap(m: Map<String, Any?>) = League(
            m["id"].str(), m["name"]?.toString() ?: "Friendly", m["url"].str(), m["animation_url"].str(),
        )
    }
}

data class Author(val id: String, val name: String) {
    fun toMap() = mapOf("id" to id, "name" to name)
    companion object { fun fromMap(m: Map<String, Any?>) = Author(m["id"].str(), m["name"].str()) }
}

data class Referee(val id: String, val name: String, val url: String) {
    fun toMap() = mapOf("id" to id, "name" to name, "url" to url)
    companion object { fun fromMap(m: Map<String, Any?>) = Referee(m["id"].str(), m["name"].str(), m["url"].str()) }
}

data class MatchData(
    val id: String,
    val league: League,
    val date: String,
    val time: String,
    val stadium: String,
    val status: String,
    val views: Int,
    val camera: Int,
    val referee: Referee,
    val homeTeam: Team,
    val awayTeam: Team,
    val type: String,
    val author: Author,
    val quality: Int = 480,
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "id" to id, "date" to date, "time" to time, "stadium" to stadium, "status" to status,
        "views" to views, "camera" to camera, "type" to type, "quality" to quality,
        "league" to league.toMap(), "referee" to referee.toMap(),
        "homeTeam" to homeTeam.toMap(), "awayTeam" to awayTeam.toMap(), "author" to author.toMap(),
    )

    companion object {
        fun fromMap(m: Map<String, Any?>) = MatchData(
            id = m["id"].str(),
            league = League.fromMap(m["league"].asMap()),
            date = m["date"].str(), time = m["time"].str(), stadium = m["stadium"].str(),
            status = m["status"].str(), views = m["views"].int(), camera = m["camera"].int(),
            type = m["type"].str(), quality = m["quality"].int(480),
            referee = Referee.fromMap(m["referee"].asMap()),
            homeTeam = Team.fromMap(m["homeTeam"].asMap()),
            awayTeam = Team.fromMap(m["awayTeam"].asMap()),
            author = Author.fromMap(m["author"].asMap()),
        )
    }
}

data class TeamData(val homeTeam: Team, val awayTeam: Team) {
    fun toMap() = mapOf("homeTeam" to homeTeam.toMap(), "awayTeam" to awayTeam.toMap())
    companion object {
        fun fromMap(m: Map<String, Any?>) = TeamData(Team.fromMap(m["homeTeam"].asMap()), Team.fromMap(m["awayTeam"].asMap()))
    }
}
