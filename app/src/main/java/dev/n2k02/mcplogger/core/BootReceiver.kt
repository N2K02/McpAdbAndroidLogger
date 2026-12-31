package dev.n2k02.mcplogger.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.n2k02.mcplogger.adb.AdbCoordinator
import dev.n2k02.mcplogger.adb.AdbRecoverySettings
import dev.n2k02.mcplogger.adb.AdbRecoveryLifecycle
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    companion object {
        internal const val RECOVERY_WORK_NAME = "adb-boot-recovery"
    }
    override fun onReceive(context: Context, intent: Intent?) {
        if (!BootActionPolicy.accepts(intent?.action)) return
        val prefs = context.getSharedPreferences("mcp_logger", Context.MODE_PRIVATE)
        val manuallyQuit = prefs.getBoolean("manual_quit", false)
        if (manuallyQuit) return
        // connectedDevice FGS may be launched on BOOT_COMPLETED for the
        // user-enabled MCP tunnel; dataSync is not permitted on Android 15+.
        if (McpBootSettings.shouldStartOnBoot(
                McpBootSettings.startOnBoot(context),
                prefs.getBoolean("mcp_server_enabled", true),
                manuallyQuit)) {
            runCatching {
                ContextCompat.startForegroundService(context,
                    Intent(context, LogMonitorService::class.java)
                        .setAction(LogMonitorService.LOCAL_START))
            }.onFailure { MonitorState.error("MCP boot restart blocked by Android") }
        }
        if (AdbCoordinator.autoStart(context)) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                RECOVERY_WORK_NAME, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<AdbRecoveryWorker>().build())
        }
    }
}
class AdbRecoveryWorker(context: Context, args: WorkerParameters) : CoroutineWorker(context, args) {
    override suspend fun doWork(): Result {
        if (!AdbCoordinator.autoStart(applicationContext) ||
            applicationContext.getSharedPreferences("mcp_logger", Context.MODE_PRIVATE)
                .getBoolean("manual_quit", false)) return Result.success()
        AdbRecoveryLifecycle.recoverOnce(applicationContext, "boot")
        return Result.success()
    }
}

/** Only the two manifest-declared broadcasts may initiate ADB or MCP startup. */
internal object BootActionPolicy {
    fun accepts(action: String?): Boolean =
        action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
}
