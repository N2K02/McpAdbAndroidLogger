package dev.n2k02.mcplogger.adb

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import androidx.work.*
import dev.n2k02.adb.core.AdbCore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Duration

/** Native ADB resilience. Device-wide timeout is read live, not cached per app.
 * USB shield is explicitly opted in; no external Shizuku server is started here. */
internal object ConnectionResilience {
    private const val TAG = "AdbResilience"
    private const val WORK = "native-adb-usb-debugging-watch"
    private const val PREF = "adb_resilience"
    private const val SHIELD = "usb_debugging_shield"
    private const val USB = "adb_enabled"
    private val mutex = Mutex()
    private fun prefs(app: Context) = app.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    fun shield(app: Context) = prefs(app).getBoolean(SHIELD, false)
    private fun allowed(app: Context): Boolean {
        ConnectionBackend.initialize(app)
        return ConnectionBackend.selected.value == ConnectionBackend.ADB && !AdbCoordinator.switching.value && !AdbRecoverySettings.manuallyQuit(app)
    }
    private fun watching(app: Context) = allowed(app) && shield(app) && (AdbRecoverySettings.watchdog(app) && AdbRecoverySettings.backgroundRecoveryAllowed(app))
    internal fun usbEnabled(value: String?) = value?.trim() == "1"
    internal fun pairingKept(value: String?): Boolean? = when (val clean = value?.trim()) {
        "0" -> true
        "null" -> false
        else -> clean?.toLongOrNull()?.takeIf { it > 0 }?.let { false }
    }
    suspend fun readPairing(app: Context, adb: AdbCore): Boolean? =
        if (!allowed(app) || !adb.state.value.connected) null
        else safely { pairingKept(adb.execVerified("settings get global adb_allowed_connection_time", 5_000)) }

    suspend fun setPairing(app: Context, adb: AdbCore, enabled: Boolean): PairingTimeout.Outcome =
        mutex.withLock {
            if (!allowed(app) || !adb.state.value.connected) return@withLock PairingTimeout.Outcome.FAILED
            safely { PairingTimeout.parse(adb.execVerified(
                if (enabled) PairingTimeout.keepCommand() else PairingTimeout.giveBackCommand(), 10_000))
            } ?: PairingTimeout.Outcome.FAILED
        }

    private suspend fun enableUsb(adb: AdbCore): Boolean =
        safely {
            if (usbEnabled(adb.execVerified("settings get global adb_enabled", 5_000))) true
            else usbEnabled(adb.execVerified(
                "settings put global adb_enabled 1 && settings get global adb_enabled", 5_000))
        } == true

    suspend fun setShield(app: Context, adb: AdbCore, enabled: Boolean): Boolean = mutex.withLock {
        if (!enabled) {
            val saved = prefs(app).edit().putBoolean(SHIELD, false).commit()
            if (saved) cancelWatch(app)
            return@withLock saved
        }
        if (!allowed(app) || !adb.state.value.connected || !enableUsb(adb)) return@withLock false
        if (!prefs(app).edit().putBoolean(SHIELD, true).commit()) return@withLock false
        syncWatch(app)
        true
    }

    suspend fun onVerifiedShell(app: Context, adb: AdbCore) {
        mutex.withLock {
            if (allowed(app) && shield(app)) {
                if (!enableUsb(adb)) Log.w(TAG, "USB debugging shield could not be verified")
                syncWatch(app)
            }
        }
    }

    private suspend fun <T> safely(block: suspend () -> T): T? =
        try { block() } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { Log.w(TAG, "Resilience operation failed", error); null }

    fun syncWatch(app: Context) {
        if (watching(app)) arm(app, ExistingWorkPolicy.KEEP) else cancelWatch(app)
    }
    fun cancelWatch(app: Context) {
        runCatching { WorkManager.getInstance(app).cancelUniqueWork(WORK) }
            .onFailure { Log.w(TAG, "USB watcher cancellation unavailable", it) }
    }
    private fun arm(app: Context, policy: ExistingWorkPolicy) {
        runCatching {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .addContentUriTrigger(Settings.Global.getUriFor(USB), false)
                .setTriggerContentUpdateDelay(Duration.ofMillis(500))
                .setTriggerContentMaxDelay(Duration.ofSeconds(1)).build()
            WorkManager.getInstance(app).enqueueUniqueWork(WORK, policy,
                OneTimeWorkRequestBuilder<UsbDebuggingResilienceWorker>().setConstraints(constraints).build())
        }.onFailure { Log.w(TAG, "USB watcher unavailable", it) }
    }
    suspend fun onUsbChanged(app: Context) {
        if (!watching(app)) return
        arm(app, ExistingWorkPolicy.APPEND_OR_REPLACE)
        mutex.withLock {
            if (watching(app) &&
                app.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED) {
                safely {
                    if (Settings.Global.getString(app.contentResolver, USB)?.trim() == "0")
                        Settings.Global.putInt(app.contentResolver, USB, 1)
                }
            }
        }
        if (watching(app)) AdbRecoveryLifecycle.recoverOnce(app, "USB debugging changed")
    }
}
class UsbDebuggingResilienceWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        try { ConnectionResilience.onUsbChanged(applicationContext) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { Log.w("AdbResilience", "USB recovery failed", error) }
        return Result.success()
    }
}
