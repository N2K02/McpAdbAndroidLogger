package dev.n2k02.mcplogger

import android.os.Bundle
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import androidx.core.content.ContextCompat
import dev.n2k02.mcplogger.adb.AdbCoordinator
import dev.n2k02.mcplogger.adb.AdbRecoveryLifecycle
import dev.n2k02.mcplogger.adb.AdbRecoverySettings
import dev.n2k02.mcplogger.core.BridgeClient
import dev.n2k02.mcplogger.core.LogMonitorService
import dev.n2k02.mcplogger.core.MonitorState
import dev.n2k02.theme.N2K02Theme
import dev.n2k02.theme.N2K02DashboardTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        LiveUpdater.init(this)
        BridgeClient.initialize(this)
        // Configuration recreation is not a new user request to undo Quit.
        if (savedInstanceState == null) {
            if (LogMonitorService.quitLifecycle.requestOpen()) AdbRecoverySettings.markForegroundOpened(this)
        }
        val opening = !LogMonitorService.quitLifecycle.quitting
        if (opening) AdbRecoveryLifecycle.start(this)
        // User-launched foreground activity may start the foreground service.
        // Local MCP stays available until Quit.
        if (opening && !getSharedPreferences("mcp_logger", MODE_PRIVATE).getBoolean("manual_quit", false) &&
            getSharedPreferences("mcp_logger", MODE_PRIVATE).getBoolean("mcp_server_enabled", true)) {
            runCatching {
                ContextCompat.startForegroundService(this,
                    Intent(this, LogMonitorService::class.java)
                        .setAction(LogMonitorService.LOCAL_START))
            }.onFailure { MonitorState.error("Local MCP startup: " + it.javaClass.simpleName) }
        }
        lifecycleScope.launch {
            if (opening && !getSharedPreferences("mcp_logger", MODE_PRIVATE).getBoolean("manual_quit", false))
                AdbCoordinator.connect(this@MainActivity)
        }
        setContent {
            N2K02Theme { N2K02DashboardTheme(coolDarkPalette = true) { LoggerApp(
                onQuit = {
                    // Persist intent before dispatch so queued recovery cannot undo Quit.
                    LogMonitorService.quitLifecycle.requestQuit()
                    AdbRecoverySettings.setManuallyQuit(this, true)
                    AdbCoordinator.verified.value = false
                    AdbRecoveryLifecycle.shutdown(this)
                    MonitorState.quit()
                    // The Service owns the asynchronous transport teardown even after UI exit.
                    startService(Intent(this, LogMonitorService::class.java)
                        .setAction(LogMonitorService.QUIT))
                    finishAndRemoveTask()
                }
            ) } }
        }
    }
    override fun onResume() {
        super.onResume()
        LiveUpdater.onResume(this)
    }
    override fun onStart() {
        super.onStart()
        LogMonitorService.setScreenOpen(true)
    }
    override fun onStop() {
        super.onStop()
        LogMonitorService.setScreenOpen(false)
    }
    override fun onDestroy() {
        // Never stop ADB recovery/discovery or MCP tunnel when the UI is destroyed;
        // their lifecycle belongs to the foreground service and explicit Quit.
        super.onDestroy()
    }
}
