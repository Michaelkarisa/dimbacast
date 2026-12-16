package com.dimbacast.dimbacast.models

enum class Teams { HOME_TEAM, AWAY_TEAM, NONE }

enum class CardType { Yellow, Red, None }

val cards: Map<String, CardType> = mapOf("None" to CardType.None, "Yellow" to CardType.Yellow, "Red" to CardType.Red)

data class ClubManager(val id: String, val name: String, val url: String) {
    fun toMap() = mapOf("id" to id, "name" to name, "url" to url)
    companion object {
        fun fromMap(m: Map<String, Any?>) = ClubManager(m["id"].str(), m["name"].str(), m["url"].str())
    }
}

data class Player(
    val id: String,
    val name: String,
    val number: Int,
    val position: String,
    val team: String,
    val isCaptain: Boolean,
    val card: CardType,
    val lineupId: String,
    val url: String,
    val nickName: String,
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "id" to id, "name" to name, "nickName" to nickName, "number" to number, "position" to position,
        "team" to team, "isCaptain" to isCaptain, "card" to card.name, "lineup_id" to lineupId, "url" to url,
    )

    companion object {
        fun fromMap(m: Map<String, Any?>) = Player(
            id = m["id"].str(), name = m["name"].str(), number = m["number"].int(),
            position = m["position"].str(), team = m["team"].str(),
            isCaptain = m["isCaptain"] as? Boolean ?: false,
            card = cards[m["card"]?.toString() ?: "None"] ?: CardType.None,
            lineupId = m["lineup_id"].str(), url = m["url"].str(), nickName = m["nickName"].str(),
        )
    }
}

/** A roster player placed on the pitch (pitch-layout concerns live here, not on Player). */
data class FieldPlayer(
    val player: Player,
    val x: Double,
    val y: Double,
    val teamColor: Int,
    val teamKey: Teams,
    /** The formation slot ('GK', 'CB', …) assigned when the layout was computed. */
    val formationPosition: String = "",
)

data class Team(
    val id: String,
    val name: String,
    val displayName: String,
    val formation: String,
    val color: Int,
    val goals: Int,
    val url: String,
    val startingPlayers: List<Player>,
    val substitutes: List<Player>,
    val managers: List<ClubManager>,
    val possession: Int,
) {
    val hasShortName: Boolean get() = displayName.trim().isNotEmpty()

    /** What to print for the club: the short display name if provided, otherwise the full name. */
    val shortLabel: String get() = if (hasShortName) displayName.trim() else name.trim()

    /**
     * Letters for a crest placeholder. Two clubs can share initials, so when [other] would produce
     * the same letters this club uses the first three letters of its name instead.
     */
    fun initials(other: Team? = null): String {
        fun words(n: String) = n.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        fun two(n: String): String {
            val w = words(n)
            if (w.isEmpty()) return "?"
            if (w.size == 1) return w.first().take(2).uppercase()
            return "${w[0][0]}${w[1][0]}".uppercase()
        }
        fun three(n: String): String {
            val w = words(n)
            if (w.isEmpty()) return "?"
            return w.first().take(3).uppercase()
        }
        val mine = two(name)
        if (other != null && two(other.name) == mine) return three(name)
        return mine
    }

    fun toMap(): Map<String, Any?> = mapOf(
        "id" to id, "name" to name, "displayName" to displayName, "formation" to formation, "color" to color,
        "goals" to goals, "url" to url, "possession" to possession,
        "startingPlayers" to startingPlayers.map { it.toMap() },
        "substitutes" to substitutes.map { it.toMap() },
        "managers" to managers.map { it.toMap() },
    )

    companion object {
        private const val FALLBACK_COLOR = 0xFF1565C0.toInt()

        /** Transparent colours make jerseys invisible, so alpha is forced to FF. */
        fun parseColor(value: Any?): Int {
            when (value) {
                null -> return FALLBACK_COLOR
                is Number -> {
                    val v = value.toLong().toInt()
                    return if ((v.toLong() and 0xFF000000L) == 0L) v or 0xFF000000.toInt() else v
                }
                is String -> if (value.isNotEmpty()) {
                    val cleaned = value.replace("#", "").replace("0x", "")
                    try {
                        if (cleaned.length == 6) return (0xFF000000L or cleaned.toLong(16)).toInt()
                        if (cleaned.length == 8) return cleaned.toLong(16).toInt()
                        cleaned.toLongOrNull()?.let { return parseColor(it) }
                    } catch (_: Exception) {}
                }
            }
            return FALLBACK_COLOR
        }

        fun fromMap(m: Map<String, Any?>) = Team(
            id = m["id"].str(), name = m["name"].str(), formation = m["formation"].str(),
            color = parseColor(m["color"]), goals = m["goals"].int(), url = m["url"].str(),
            startingPlayers = m["startingPlayers"].asList().map { Player.fromMap(it.asMap()) },
            substitutes = m["substitutes"].asList().map { Player.fromMap(it.asMap()) },
            managers = m["managers"].asList().map { ClubManager.fromMap(it.asMap()) },
            displayName = m["displayName"].str(), possession = m["possession"].int(50),
        )
    }
}
