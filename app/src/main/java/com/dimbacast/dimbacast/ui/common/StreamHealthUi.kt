package com.dimbacast.dimbacast.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.AppText
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.services.HealthLevel
import com.dimbacast.dimbacast.services.StreamHealth

fun HealthLevel.label(): String = when (this) {
    HealthLevel.MEASURING -> "MEASURING"
    HealthLevel.OFFLINE -> "OFFLINE"
    HealthLevel.STRUGGLING -> "STRUGGLING"
    HealthLevel.GOOD -> "GOOD"
    HealthLevel.EXCELLENT -> "EXCELLENT"
}

fun HealthLevel.color(): Color = when (this) {
    HealthLevel.MEASURING -> AppColors.onMediaTextSecondary
    HealthLevel.OFFLINE, HealthLevel.STRUGGLING -> AppColors.liveOnInk
    HealthLevel.GOOD -> Color(0xFF7DDC9A)
    HealthLevel.EXCELLENT -> Color(0xFF5FD6C8)
}

/** Colour dot + word, for dark surfaces (the top bar, over the camera). [compact] shows the dot only. */
@Composable
fun StreamHealthPill(health: StreamHealth, modifier: Modifier = Modifier, compact: Boolean = false, filled: Boolean = false) {
    val r = rs()
    val c = health.level.color()
    val text = health.level.label()
    val ratio = if (health.ratio > 0) ", network over workload ${"%.2f".format(health.ratio)}" else ""
    Row(
        modifier.semantics { contentDescription = "Stream health $text$ratio" }
            .then(if (filled) Modifier.clip(RoundedCornerShape(r.dp(14))).background(AppColors.ink).padding(horizontal = r.dp(10), vertical = r.dp(4)) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(r.dp(12)).clip(CircleShape).background(c))
        if (!compact) {
            Spacer(Modifier.width(r.dp(6)))
            Text(text, style = AppText.display(r.fs(if (filled) 16 else 17), AppColors.onMediaText), maxLines = 1)
        }
    }
}
