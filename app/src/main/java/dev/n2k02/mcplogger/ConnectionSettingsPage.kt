package dev.n2k02.mcplogger

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.n2k02.mcplogger.adb.*
import dev.n2k02.adb.core.AdbConnectionSettingsPage
import dev.n2k02.adb.core.AdbHomeSetupPage
import dev.n2k02.adb.core.SharedAdbPairingAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ConnectionSettingsPage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val selected by ConnectionBackend.selected.collectAsState()
    val switching by AdbCoordinator.switching.collectAsState()
    var pending by remember(selected) { mutableStateOf(selected ?: ConnectionBackend.initialSuggestion()) }
    var message by remember { mutableStateOf("") }
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Connection method", style = MaterialTheme.typography.titleMedium)
                ConnectionBackend.entries.forEach { backend ->
                    Row(Modifier.fillMaxWidth().selectable(selected = pending == backend,
                        enabled = !switching, role = Role.RadioButton, onClick = { pending = backend })) {
                        RadioButton(selected = pending == backend, enabled = !switching, onClick = null,
                            modifier = Modifier.padding(12.dp))
                        Column(Modifier.padding(top = 8.dp)) {
                            Text(backend.title)
                            Text(if (backend == ConnectionBackend.ADB) "Android Wireless debugging"
                                else "Shizuku shell service", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                Button(enabled = !switching && selected != pending, onClick = {
                    scope.launch {
                        try {
                            message = if (AdbCoordinator.select(context, pending)) {
                                AdbCoordinator.connect(context, userInitiated = true)
                                ""
                            } else "Finish running logcat or MCP requests before switching."
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { message = "Connection change failed. Retry." }
                    }
                }, modifier = Modifier.fillMaxWidth()) { Text(if (selected == null) "Confirm connection method" else "Switch connection") }
                if (message.isNotEmpty()) Text(message)
            }
        }
        if (!switching) when (selected) {
            ConnectionBackend.ADB -> NativeAdbSettings()
            ConnectionBackend.SHIZUKU -> {
                ShizukuSettingsPage()
                Text("ADB pairing and USB debugging resilience for an external Shizuku server are managed by its host (LocalAdb or Shizuku).",
                    style = MaterialTheme.typography.bodySmall)
            }
            null -> Text("Confirm a method before granting shell access.")
        }
    }
}

@Composable
private fun NativeAdbSettings() {
    val context = LocalContext.current
    val adb = remember(context.applicationContext) { SharedAdbHostAdapter.core(context) }
    val lifecycle = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var resumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }
    val accessibilityEnabled = remember(resumeTick) {
        SharedAdbPairingAccessibilityService.isEnabled(context, PairingAccessibilityService::class.java)
    }
    val openAccessibility = {
        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }
    AdbHomeSetupPage(adb, accessibilityEnabled, openAccessibility)
    OutlinedButton(onClick = { scope.launch { AdbCoordinator.connect(context, userInitiated = true) } },
        modifier = Modifier.fillMaxWidth()) { Text("Retry ADB connection") }
    AdbConnectionSettingsPage(adb, accessibilityEnabled, openAccessibility)
    ConnectionResilienceCard(adb, resumeTick)
}
