package dev.n2k02.mcplogger

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.LocalDensity
import dev.n2k02.theme.N2K02DashboardPanel
import dev.n2k02.theme.N2K02DashboardMetric
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.n2k02.mcplogger.core.MonitorState
import java.text.DateFormat
import java.util.Date

/** Home shows connection health, local issues and MCP activity. Manual Logcat stays in Logs. */
@Composable
internal fun HomeDashboard(
    modifier: Modifier = Modifier,
    onAdb: () -> Unit,
    onMcp: () -> Unit,
    onIssues: () -> Unit = {},
) {
    val inFlight by MonitorState.mcpToolsInFlight.collectAsState()
    val mcpReadCount by MonitorState.mcpReadCount.collectAsState()
    val mcpLastReadAt by MonitorState.mcpLastReadAt.collectAsState()
    val tunnel by MonitorState.tunnel.collectAsState()
    val backend by dev.n2k02.mcplogger.adb.ConnectionBackend.selected.collectAsState()
    val verified by dev.n2k02.mcplogger.adb.AdbCoordinator.verified.collectAsState()
    val mcpActive = inFlight.isNotEmpty()

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())
        .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {

        // Connection health is visible immediately; no duplicated status rows.
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Text("Connection status", style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stack = maxWidth < 320.dp || LocalDensity.current.fontScale >= 1.3f
                val connection: @Composable (Modifier) -> Unit = { tileModifier ->
                    HomeConnectionTile(backend?.title ?: "Connection",
                        if (verified) "Shell UID 2000" else "Setup required",
                        Icons.Rounded.SettingsInputAntenna,
                        HomeBadgePolicy.adb(verified, false), tileModifier, onAdb)
                }
                val mcp: @Composable (Modifier) -> Unit = { tileModifier ->
                    HomeConnectionTile("MCP",
                        when (tunnelTone(tunnel)) {
                            Tone.GOOD -> "Public endpoint"
                            Tone.BUSY -> "Connecting…"
                            else -> "Check connection"
                        },
                        Icons.Rounded.Cloud,
                        HomeBadgePolicy.mcp(tunnel, mcpActive), tileModifier, onMcp)
                }
                if (stack) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        connection(Modifier.fillMaxWidth())
                        mcp(Modifier.fillMaxWidth())
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        connection(Modifier.weight(1f))
                        mcp(Modifier.weight(1f))
                    }
                }
            }
        }

        LocalIssuesHomeCard(onIssues)

        N2K02DashboardPanel(modifier = Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CardHeader(Icons.Rounded.Cloud, "MCP activity",
                    if (mcpActive) Tone.BUSY else Tone.IDLE,
                    if (mcpActive) "Reading" else "Idle",
                    subtitle = "On-demand diagnostics · separate from manual Logs")
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    if (maxWidth < 272.dp || LocalDensity.current.fontScale >= 1.3f) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            HomeInlineMetric("MCP Logcat reads", mcpReadCount.toString(), Modifier.fillMaxWidth(),
                                emphasized = true)
                            HomeInlineMetric("Tools active", inFlight.size.toString(), Modifier.fillMaxWidth())
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            HomeInlineMetric("MCP Logcat reads", mcpReadCount.toString(),
                                Modifier.weight(1f), emphasized = true)
                            HomeInlineMetric("Tools active", inFlight.size.toString(), Modifier.weight(1f))
                        }
                    }
                }
                Text("Last MCP Logcat read: " +
                    if (mcpLastReadAt == 0L) "—"
                    else DateFormat.getTimeInstance(DateFormat.SHORT)
                        .format(Date(mcpLastReadAt)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { MonitorState.resetMcpHomeStatistics() },
                    modifier = Modifier.align(Alignment.End)) {
                    Icon(Icons.Rounded.RestartAlt, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Reset MCP statistics")
                }
            }
        }
    }
}

@Composable
private fun HomeInlineMetric(label: String, value: String, modifier: Modifier,
    emphasized: Boolean = false) {
    N2K02DashboardMetric(label = label, value = value, modifier = modifier,
        tone = if (emphasized) dev.n2k02.theme.N2K02DashboardTone.INFO
            else dev.n2k02.theme.N2K02DashboardTone.NEUTRAL, compact = true)
}

/** Two compact, separately navigable connection cards instead of repeated rows. */
@Composable
private fun HomeConnectionTile(title: String, subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector, badge: HomeBadge,
    modifier: Modifier = Modifier, onClick: () -> Unit) {
    OutlinedCard(onClick = onClick, modifier = modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(7.dp))
                Text(title, style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Icon(Icons.Rounded.ChevronRight,
                    contentDescription = "Open " + title + " connection",
                    modifier = Modifier.size(16.dp))
            }
            StatusBadge(badge.label, badge.tone)
            Text(subtitle, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
