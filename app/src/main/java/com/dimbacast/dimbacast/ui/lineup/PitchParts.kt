package com.dimbacast.dimbacast.ui.lineup

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.AppText
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.models.CardType
import com.dimbacast.dimbacast.models.Player
import com.dimbacast.dimbacast.sports.PlacedPlayer

/** Kit colours: home blue, away orange, goalkeeper navy with a yellow number. */
class KitColors(val shirt: Color, val number: Color) {
    companion object {
        fun of(side: String, goalkeeper: Boolean): KitColors {
            if (goalkeeper) return KitColors(AppColors.ink, AppColors.yellowCard)
            return if (side == "Home") KitColors(AppColors.home, Color.White) else KitColors(AppColors.awayFill, AppColors.textPrimary)
        }
    }
}

/** A football shirt with the squad number on it. [size] is the width in dp (not scaled). */
@Composable
fun JerseyIcon(kit: KitColors, modifier: Modifier = Modifier, number: Int? = null, size: Dp = 52.dp, card: CardType = CardType.None, captain: Boolean = false) {
    val h = size * 44f / 48f
    Box(modifier.size(size, h)) {
        Canvas(Modifier.size(size, h)) {
            val sx = this.size.width / 48f; val sy = this.size.height / 44f
            fun p(x: Float, y: Float) = Offset(x * sx, y * sy)
            val path = Path().apply {
                moveTo(p(14f, 2f).x, p(14f, 2f).y); lineTo(p(4f, 8f).x, p(4f, 8f).y); lineTo(p(1f, 18f).x, p(1f, 18f).y)
                lineTo(p(9f, 21f).x, p(9f, 21f).y); lineTo(p(11f, 19f).x, p(11f, 19f).y); lineTo(p(11f, 42f).x, p(11f, 42f).y)
                lineTo(p(37f, 42f).x, p(37f, 42f).y); lineTo(p(37f, 19f).x, p(37f, 19f).y); lineTo(p(39f, 21f).x, p(39f, 21f).y)
                lineTo(p(47f, 18f).x, p(47f, 18f).y); lineTo(p(44f, 8f).x, p(44f, 8f).y); lineTo(p(34f, 2f).x, p(34f, 2f).y)
                quadraticBezierTo(p(30f, 8f).x, p(30f, 8f).y, p(24f, 8f).x, p(24f, 8f).y)
                quadraticBezierTo(p(18f, 8f).x, p(18f, 8f).y, p(14f, 2f).x, p(14f, 2f).y)
                close()
            }
            // Soft drop shadow, then fill and white outline.
            translate(0f, 1.5f.dp.toPx()) { drawPath(path, Color(0x44000000)) }
            drawPath(path, kit.shirt)
            drawPath(path, Color.White, style = Stroke(2.2f * sx.coerceAtLeast(0.5f), join = StrokeJoin.Round))
        }
        if (number != null) {
            Box(Modifier.fillMaxSize().padding(top = h * 0.18f), contentAlignment = Alignment.Center) {
                Text("$number", style = AppText.display((size.value * 0.42f).sp, kit.number, letterSpacing = 0.sp))
            }
        }
        if (card != CardType.None) {
            Box(
                Modifier.align(Alignment.TopEnd).offset(x = size * 0.04f, y = -size * 0.04f).size(size * 0.2f, size * 0.28f)
                    .clip(RoundedCornerShape(2.dp)).background(if (card == CardType.Red) AppColors.redCard else AppColors.yellowCard)
                    .border(1.dp, AppColors.textPrimary, RoundedCornerShape(2.dp)),
            )
        }
        if (captain) {
            Box(
                Modifier.align(Alignment.BottomStart).offset(x = -size * 0.04f, y = -h * 0.06f).size(size * 0.26f).clip(CircleShape).background(Color.White),
                contentAlignment = Alignment.Center,
            ) { Text("C", style = AppText.body((size.value * 0.17f).sp, AppColors.textPrimary, FontWeight.Black)) }
        }
    }
}

/** Short name for the chip under a shirt: nickname if the club set one, otherwise the surname, capped. */
fun shortName(p: Player, max: Int = 9): String {
    val raw = if (p.nickName.trim().isNotEmpty()) p.nickName.trim() else p.name.trim().split(Regex("\\s+")).last()
    return if (raw.length <= max) raw else raw.substring(0, max)
}

/** A player on the pitch: shirt + name. One tap target. Selected = yellow frame. */
@Composable
fun PlayerMarker(player: Player, side: String, modifier: Modifier = Modifier, selected: Boolean = false, enabled: Boolean = true, scale: Float = 1f, onTap: (() -> Unit)? = null) {
    val kit = KitColors.of(side, player.position.uppercase() == "GK")
    val w = (46f * scale).dp
    val shape = RoundedCornerShape((12f * scale).dp)
    Column(
        modifier.alpha(if (enabled) 1f else 0.55f)
            .semantics { contentDescription = "${player.number} ${player.name}"; this.selected = selected }
            .clip(shape).background(if (selected) Color(0x664A6A10) else Color.Transparent)
            .border((2.5f * scale).dp, if (selected) AppColors.yellowCard else Color.Transparent, shape)
            .then(if (enabled && onTap != null) Modifier.clickable { onTap() } else Modifier)
            .padding(horizontal = (4f * scale).dp, vertical = (2f * scale).dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        JerseyIcon(kit, number = player.number, size = w, card = player.card, captain = player.isCaptain)
        Box(Modifier.padding(top = (2f * scale).dp).clip(RoundedCornerShape((10f * scale).dp)).background(Color(0xCC0B1F3A)).padding(horizontal = (8f * scale).dp, vertical = (2f * scale).dp)) {
            Text(shortName(player), style = AppText.body((13f * scale).sp, if (selected) Color(0xFFFFF3B0) else Color.White, FontWeight.Bold), maxLines = 1)
        }
    }
}

/**
 * A striped football pitch with one club's eleven. The club always attacks to the right with its goalkeeper
 * on the left, for both clubs, so a scorer is found in the same place whichever side is being logged.
 */
@Composable
fun PitchView(players: List<PlacedPlayer>, side: String, modifier: Modifier = Modifier, selectedId: String? = null, isEnabled: ((PlacedPlayer) -> Boolean)? = null, onPick: ((PlacedPlayer) -> Unit)? = null) {
    BoxWithConstraints(modifier.clip(RoundedCornerShape(rs().dp(20)))) {
        val scale = (maxHeight.value / 420f).coerceIn(0.62f, 1.15f)
        val markerW = 62f * scale; val markerH = 66f * scale
        Canvas(Modifier.fillMaxSize()) {
            val stripes = 10
            val sw = size.width / stripes
            for (i in 0 until stripes) drawRect(if (i % 2 == 0) AppColors.pitchLight else AppColors.pitchDark, Offset(i * sw, 0f), Size(sw + 1, size.height))
            val line = Stroke(3.dp.toPx())
            val mid = size.width / 2
            drawLine(AppColors.pitchLine, Offset(mid, 0f), Offset(mid, size.height), line.width)
            drawCircle(AppColors.pitchLine, size.height * 0.22f, Offset(mid, size.height / 2), style = line)
            val boxW = size.width * 0.12f; val boxH = size.height * 0.43f; val top = (size.height - boxH) / 2
            drawRect(AppColors.pitchLine, Offset(-3.dp.toPx(), top), Size(boxW + 3.dp.toPx(), boxH), style = line)
            drawRect(AppColors.pitchLine, Offset(size.width - boxW, top), Size(boxW + 3.dp.toPx(), boxH), style = line)
        }
        for (pp in players) {
            val x = (pp.x.toFloat() / 100f * maxWidth.value - markerW / 2).coerceIn(0f, (maxWidth.value - markerW).coerceAtLeast(0f))
            val y = (pp.y.toFloat() / 100f * maxHeight.value - markerH / 2).coerceIn(0f, (maxHeight.value - markerH).coerceAtLeast(0f))
            androidx.compose.runtime.key(pp.player.id) {
                PlayerMarker(
                    pp.player, side, Modifier.offset(x.dp, y.dp), selected = pp.player.id == selectedId,
                    enabled = isEnabled?.invoke(pp) ?: true, scale = scale, onTap = onPick?.let { cb -> { cb(pp) } },
                )
            }
        }
    }
}
