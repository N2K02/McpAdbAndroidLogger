package dev.n2k02.mcplogger.adb

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.n2k02.adb.core.AdbCore
import kotlinx.coroutines.launch

/** Same card grouping as LocalAdb. Only the confirmed native ADB backend can change settings. */
@Composable
internal fun ConnectionResilienceCard(adb: AdbCore, resumeTick: Int, enabled: Boolean = true) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val state by adb.state.collectAsState()
    var keep by remember { mutableStateOf<Boolean?>(null) }
    var shield by remember { mutableStateOf(ConnectionResilience.shield(app)) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    LaunchedEffect(state.connected, resumeTick) {
        keep = ConnectionResilience.readPairing(app, adb)
        shield = ConnectionResilience.shield(app)
    }
    Card(
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Keep Shizuku running", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            ResilienceToggle("Keep pairing past 7 days",
                "Disable Android's ADB authorization timeout for all paired devices. Turning off restores the previous setting if recorded.",
                keep == true, enabled && state.connected && keep != null && !busy) { checked ->
                busy = true
                scope.launch {
                    try {
                        val result = ConnectionResilience.setPairing(app, adb, checked)
                        keep = ConnectionResilience.readPairing(app, adb)
                        message = when (result) {
                            PairingTimeout.Outcome.KEPT, PairingTimeout.Outcome.ALREADY_OFF -> "Pairing will not expire."
                            PairingTimeout.Outcome.GIVEN_BACK -> "Android's pairing expiry restored."
                            PairingTimeout.Outcome.NOTHING_TO_GIVE_BACK -> "No previous timeout was recorded. Manage it in Android Developer options."
                            PairingTimeout.Outcome.FAILED -> "Could not change the timeout. Retry when ADB is verified."
                        }
                    } finally { busy = false }
                }
            }
            ResilienceToggle("Survive Wi-Fi loss",
                "Keeps USB debugging on without a cable, reducing adbd restarts. With the watchdog and secure settings permission, automatically restores USB debugging. This affects the whole device; disabling stops this app's shield, not USB debugging itself.",
                shield, enabled && !busy && (state.connected || shield)) { checked ->
                busy = true
                scope.launch {
                    try {
                        val applied = ConnectionResilience.setShield(app, adb, checked)
                        shield = ConnectionResilience.shield(app)
                        message = if (applied) {
                            if (checked) "USB debugging shield enabled." else "This app's USB debugging shield disabled."
                        } else "Could not verify USB debugging. Retry with ADB connected."
                    } finally { busy = false }
                }
            }
            if (!state.connected) Text("Connect ADB to manage device-wide settings.", style = MaterialTheme.typography.bodySmall)
            if (state.connected && keep == true && message.isEmpty())
                Text("Pairing will not expire.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ResilienceToggle(title: String, subtitle: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = change)
    }
}
