package dev.n2k02.mcplogger

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.luminance
import dev.n2k02.theme.N2K02DashboardTone
import dev.n2k02.theme.N2K02DashboardSectionHeader
import dev.n2k02.theme.N2K02DashboardStatusChip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Status tone mapped onto the n2k02 theme's Material 3 color roles. */
internal enum class Tone { GOOD, BUSY, BAD, IDLE }

internal fun Tone.dashboardTone(): N2K02DashboardTone = when (this) {
    Tone.GOOD -> N2K02DashboardTone.GOOD
    Tone.BUSY -> N2K02DashboardTone.INFO
    Tone.BAD -> N2K02DashboardTone.ERROR
    Tone.IDLE -> N2K02DashboardTone.NEUTRAL
}

internal data class ToneColors(val container: Color, val content: Color, val dot: Color)

@Composable
internal fun Tone.colors(): ToneColors {
    val c = MaterialTheme.colorScheme
    if (c.surface.luminance() <= 0.5f) {
        val tone = dashboardTone().colorsFor(c.surfaceContainerLow)
        return ToneColors(tone.container, tone.ink, dashboardTone().colorsFor(c.background).surfaceInk)
    }
    return when (this) {
        Tone.GOOD -> ToneColors(c.primaryContainer, c.onPrimaryContainer, c.primary)
        Tone.BUSY -> ToneColors(c.tertiaryContainer, c.onTertiaryContainer, c.tertiary)
        Tone.BAD -> ToneColors(c.errorContainer, c.onErrorContainer, c.error)
        Tone.IDLE -> ToneColors(c.surfaceVariant, c.onSurfaceVariant, c.outline)
    }
}

internal fun adbTone(status: String) =
    if (status.startsWith("UID 2000 verified")) Tone.GOOD else Tone.BAD

internal fun localMcpTone(status: String) = when {
    status == "Local server running" -> Tone.GOOD
    status == "Stopped" || status.isBlank() -> Tone.IDLE
    else -> Tone.BAD
}

internal fun tunnelTone(status: String) = when {
    status == "Public MCP connected" -> Tone.GOOD
    status.contains("reconnect", true) -> Tone.BUSY
    // Before "connect": a lost connection must not read as one being made.
    status.contains("unavailable", true) || status.contains("disconnected", true) ||
        status.contains("not configured", true) || status.contains("offline", true) ||
        status.contains("expired", true) || status.contains("stopped", true) -> Tone.BAD
    status.contains("connect", true) || status.contains("starting", true) ||
        status.contains("request", true) -> Tone.BUSY
    else -> Tone.BAD
}

/** Pill badge: colored dot + short label on a tonal container. */
@Composable
internal fun StatusBadge(label: String, tone: Tone, modifier: Modifier = Modifier) {
    N2K02DashboardStatusChip(text = label, tone = tone.dashboardTone(),
        modifier = modifier, compact = true)
}


/** Shared responsive card header: semantic status ink, never a truncated badge. */
@Composable
internal fun CardHeader(icon: ImageVector, title: String, tone: Tone,
    badge: String?, subtitle: String? = null, trailing: (@Composable () -> Unit)? = null) {
    N2K02DashboardSectionHeader(title = title, icon = icon,
        tone = tone.dashboardTone(), subtitle = subtitle, status = badge,
        statusTone = tone.dashboardTone(), compact = true, trailingAction = trailing)
}
