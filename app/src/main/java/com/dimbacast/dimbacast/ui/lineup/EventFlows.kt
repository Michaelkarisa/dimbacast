package com.dimbacast.dimbacast.ui.lineup

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.AppText
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.models.CardType
import com.dimbacast.dimbacast.models.GoalType
import com.dimbacast.dimbacast.models.Player
import com.dimbacast.dimbacast.services.StreamingService
import com.dimbacast.dimbacast.sports.RuleVerdict
import com.dimbacast.dimbacast.sports.Severity
import com.dimbacast.dimbacast.ui.common.BottomSheetDialog
import com.dimbacast.dimbacast.ui.common.ConsoleButton
import com.dimbacast.dimbacast.ui.common.ConsoleTone
import com.dimbacast.dimbacast.ui.common.DashedButton

/**
 * Who scored, how, and (optionally) who assisted. The score on the top bar moves immediately; nothing is
 * sent until CONFIRM GOAL, and closing the screen puts the score back.
 */
@Composable
fun GoalFlowScreen(s: StreamingService, side: String, onClose: () -> Unit) {
    val r = rs()
    var scorer by remember { mutableStateOf<Player?>(null) }
    var assist by remember { mutableStateOf<Player?>(null) }
    var type by remember { mutableStateOf(GoalType.REGULAR) }
    var pickingAssist by remember { mutableStateOf(false) }
    var confirmed by remember { mutableStateOf(false) }
    fun credited(t: String) = if (GoalType.creditsOpponent(t)) s.lineup.otherSide(side) else side
    fun clubName(sd: String) = s.lineup.team(sd).shortLabel

    val typeNow by rememberUpdatedState(type)
    val confirmedNow by rememberUpdatedState(confirmed)
    DisposableEffect(Unit) {
        s.match.proposeGoal(credited(type))
        onDispose { if (!confirmedNow) s.match.cancelGoalProposal(credited(typeNow)) }
    }

    fun setType(t: String) {
        if (t == type) return
        s.match.cancelGoalProposal(credited(type))
        type = t
        if (!GoalType.allowsAssist(t)) assist = null
        s.match.proposeGoal(credited(t))
    }

    if (pickingAssist) {
        PickerScaffold(
            s, side, "Who assisted?", { pickingAssist = false },
            selected = assist ?: scorer,
            selectedSubtitle = if (assist == null) "Scorer · tap a team-mate" else "Assist · ${clubName(side)}",
            isEnabled = { it.player.id != scorer?.id }, onPick = { assist = it.player },
            actions = {
                ConsoleButton(Modifier.fillMaxWidth(), tone = ConsoleTone.PRIMARY, height = 52f, onTap = { pickingAssist = false }) { Text("DONE", style = AppText.display(r.fs(20))) }
            },
        ) { Text("An assist is optional. Tap the player who set it up, then Done.", style = AppText.body(r.fs(14), AppColors.textSecondary)) }
        return
    }

    val own = GoalType.creditsOpponent(type)
    PickerScaffold(
        s, side, "Who scored?", onClose, selected = scorer, selectedSubtitle = clubName(side),
        onPick = { pp -> scorer = pp.player; if (assist?.id == pp.player.id) assist = null },
        actions = {
            ConsoleButton(
                Modifier.fillMaxWidth(), tone = ConsoleTone.PRIMARY, height = 58f,
                onTap = scorer?.let { sc ->
                    {
                        val goal = s.events.logGoal(credited(type), sc, type)
                        assist?.let { a -> s.events.addAssist(goal, a) }
                        confirmed = true
                        onClose()
                    }
                },
            ) { Text("CONFIRM GOAL", style = AppText.display(r.fs(22))) }
        },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            // 2-column grid of goal types (4 chips, never scrolls on its own).
            GoalType.common.chunked(2).forEachIndexed { rowIdx, rowTypes ->
                if (rowIdx > 0) Spacer(Modifier.height(r.dp(8)))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(r.dp(8))) {
                    rowTypes.forEach { t ->
                        ConsoleButton(Modifier.weight(1f).aspectRatio(1.9f), tone = if (t == type) ConsoleTone.PRIMARY else ConsoleTone.NEUTRAL, expand = true, onTap = { setType(t) }) {
                            Text(GoalType.label(t), style = AppText.body(r.fs(15), if (t == type) AppColors.onMediaText else AppColors.textPrimary, FontWeight.ExtraBold))
                        }
                    }
                    if (rowTypes.size == 1) Spacer(Modifier.weight(1f))
                }
            }
            if (own) Text("Own goal counts for ${clubName(credited(type))}.", style = AppText.body(r.fs(14), AppColors.textSecondary), modifier = Modifier.padding(top = r.dp(8)))
            if (GoalType.allowsAssist(type)) {
                Spacer(Modifier.height(r.dp(10)))
                val a = assist
                if (a == null) {
                    DashedButton(Modifier.fillMaxWidth(), height = 52f, onTap = if (scorer == null) null else ({ pickingAssist = true })) { Text("+ Add assist") }
                } else {
                    ConsoleButton(Modifier.fillMaxWidth(), height = 52f, onTap = { assist = null }, padding = PaddingValues(horizontal = r.dp(10))) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("Assist · ${a.number} ${shortName(a)}", maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f), style = AppText.body(r.fs(15), weight = FontWeight.Bold))
                            Icon(Icons.Filled.Close, null, modifier = Modifier.size(r.dp(20)))
                        }
                    }
                }
            }
        }
    }
}

/**
 * Substitution in two taps: the player going off (on the pitch), then the player coming on (from the bench
 * list). The bench is ordered so the most natural replacement is first and pre-selected, but any bench
 * player may be chosen. Rules that DO apply are checked by the sport.
 */
@Composable
fun SubFlowScreen(s: StreamingService, side: String, onClose: () -> Unit) {
    val r = rs()
    var off by remember { mutableStateOf<Player?>(null) }
    var on by remember { mutableStateOf<Player?>(null) }
    var confirmMessage by remember { mutableStateOf<String?>(null) }
    val club = s.lineup.team(side).shortLabel
    val policy = s.rules.substitutions
    val used = s.lineup.subsUsed(side)
    val o = off
    val ranked = if (o == null) emptyList() else s.rules.rankBench(o, s.lineup.bench(side))
    val verdict = if (o != null && on != null) s.events.checkSub(side, o, on!!) else RuleVerdict.OK

    fun chooseOff(p: Player) {
        val best = s.rules.rankBench(p, s.lineup.bench(side)).firstOrNull { !s.events.checkSub(side, p, it).blocks }
        off = p; on = best
    }
    fun doLog() { val a = off; val b = on; if (a != null && b != null) { s.events.logSub(side, a, b); onClose() } }

    confirmMessage?.let { msg ->
        AlertDialog(
            onDismissRequest = { confirmMessage = null },
            title = { Text("Check this substitution") }, text = { Text(msg) },
            dismissButton = { TextButton(onClick = { confirmMessage = null }) { Text("Cancel") } },
            confirmButton = { TextButton(onClick = { confirmMessage = null; doLog() }) { Text("Log it") } },
        )
    }

    PickerScaffold(
        s, side, if (o == null) "Who goes off?" else "Who comes on?", onClose,
        selected = o, selectedSubtitle = if (o == null) "" else "Going off · $club",
        isEnabled = { it.player.card != CardType.Red }, onPick = { chooseOff(it.player) },
        actions = {
            ConsoleButton(
                Modifier.fillMaxWidth(), tone = ConsoleTone.PRIMARY, height = 58f,
                onTap = if (o != null && on != null && !verdict.blocks) ({
                    if (verdict.needsConfirm) confirmMessage = verdict.message else doLog()
                }) else null,
            ) { Text("CONFIRM SUB", style = AppText.display(r.fs(22))) }
        },
    ) {
        if (o == null) {
            Text("Tap the player leaving the pitch.\n\nSubstitutions used: $used of ${policy.maxSubstitutions}.", style = AppText.body(r.fs(14), AppColors.textSecondary))
        } else {
            Column(Modifier.fillMaxWidth()) {
                if (ranked.isEmpty()) Text("No substitutes left on the bench.", style = AppText.body(r.fs(14), AppColors.textSecondary))
                else LazyColumn(Modifier.weight(1f)) {
                    items(ranked, key = { it.id }) { p ->
                        BenchRow(p, selected = on?.id == p.id, enabled = !s.events.checkSub(side, o, p).blocks, onTap = { on = p })
                    }
                }
                if (verdict.message.isNotEmpty()) {
                    Text(verdict.message, modifier = Modifier.padding(top = r.dp(4)), style = AppText.body(r.fs(14), if (verdict.severity == Severity.NOTE) AppColors.textSecondary else AppColors.error, FontWeight.SemiBold))
                }
            }
        }
    }
}

private class CardOption(val label: String, val enabled: Boolean, val tone: ConsoleTone, val card: CardType, val fill: Color? = null, val lead: (@Composable () -> Unit)? = null, val secondYellow: Boolean = false)

/**
 * Who was booked, and with what. Tapping a card commits it (a mis-tap is one tap to undo from the history).
 * A player who already has a yellow is offered "2nd yellow" first and can no longer be shown a plain yellow.
 */
@Composable
fun CardFlowScreen(s: StreamingService, side: String, onClose: () -> Unit) {
    val r = rs()
    var player by remember { mutableStateOf<Player?>(null) }
    var showBench by remember { mutableStateOf(false) }
    val club = s.lineup.team(side).shortLabel
    val p = player
    val already = when {
        p == null -> ""
        p.card == CardType.Yellow -> "Yellow card already"
        p.card == CardType.Red -> "Already sent off"
        else -> club
    }

    @Composable fun chip(c: Color) = Box(Modifier.size(14.dp, 20.dp).clip(RoundedCornerShape(3.dp)).background(c))
    fun options(pl: Player): List<CardOption> {
        val hasYellow = pl.card == CardType.Yellow
        val sentOff = pl.card == CardType.Red
        val list = listOf(
            CardOption("YELLOW", !hasYellow && !sentOff, ConsoleTone.NEUTRAL, CardType.Yellow, Color(0xFFFFE680), lead = { chip(AppColors.yellowCard) }),
            CardOption("2ND YELLOW", hasYellow, ConsoleTone.NEUTRAL, CardType.Red, secondYellow = true, lead = { Row { chip(AppColors.yellowCard); Spacer(Modifier.width(4.dp)); chip(AppColors.redCard) } }),
            CardOption("STRAIGHT RED", !sentOff, ConsoleTone.DANGER, CardType.Red),
        )
        // Relevant choices first, unavailable ones last (as in the design).
        return list.filter { it.enabled } + list.filter { !it.enabled }
    }

    if (showBench) {
        val team = s.lineup.team(side)
        val people = team.substitutes + team.managers.map {
            Player(it.id, it.name, 0, "Coach", team.id, false, CardType.None, "", it.url, "")
        }
        BenchCardSheet(people, onDismiss = { showBench = false }) { who, card ->
            showBench = false
            s.events.logCard(side, who, card)
            onClose()
        }
    }

    PickerScaffold(
        s, side, "Who was booked?", onClose, selected = p, selectedSubtitle = already, onPick = { player = it.player },
        actions = { DashedButton(Modifier.fillMaxWidth(), height = 52f, onTap = { showBench = true }) { Text("Coach or bench") } },
    ) {
        if (p == null) {
            Text("Tap the player, then choose the card.", style = AppText.body(r.fs(14), AppColors.textSecondary))
        } else {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                options(p).forEach { o ->
                    Box(Modifier.padding(bottom = r.dp(8))) {
                        ConsoleButton(
                            Modifier.fillMaxWidth(), height = 56f, tone = o.tone, fill = if (o.enabled) o.fill else null,
                            onTap = if (o.enabled) ({ s.events.logCard(side, p, o.card, o.secondYellow); onClose() }) else null,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                o.lead?.let { it(); Spacer(Modifier.width(r.dp(8))) }
                                Text(o.label, style = AppText.display(r.fs(20)))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BenchCardSheet(people: List<Player>, onDismiss: () -> Unit, onPicked: (Player, CardType) -> Unit) {
    val r = rs()
    var sel by remember { mutableStateOf<Player?>(null) }
    BottomSheetDialog(onDismiss) {
        Column(Modifier.padding(r.dp(12)), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("COACH OR BENCH", style = AppText.display(r.fs(20)))
            Spacer(Modifier.height(r.dp(8)))
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                if (people.isEmpty()) Text("No bench or staff listed for this club.", modifier = Modifier.padding(r.dp(16)))
                people.forEach { p -> BenchRow(p, selected = sel?.id == p.id, tag = if (p.number == 0) "Coach" else null, onTap = { sel = p }) }
            }
            Spacer(Modifier.height(r.dp(8)))
            Row(Modifier.fillMaxWidth()) {
                ConsoleButton(Modifier.weight(1f), height = 52f, fill = Color(0xFFFFE680), onTap = sel?.let { p -> { onPicked(p, CardType.Yellow) } }) { Text("YELLOW", style = AppText.display(r.fs(20))) }
                Spacer(Modifier.width(r.dp(10)))
                ConsoleButton(Modifier.weight(1f), tone = ConsoleTone.DANGER, height = 52f, onTap = sel?.let { p -> { onPicked(p, CardType.Red) } }) { Text("RED", style = AppText.display(r.fs(20))) }
            }
        }
    }
}
