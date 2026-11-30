package dev.n2k02.mcplogger.adb

import android.content.Context
import android.content.pm.PackageManager
import dev.n2k02.adb.core.*

/** Native ADB uses LocalADB's shared core and the logger's existing private key. */
internal object SharedAdbHostAdapter {
    @Volatile private var active: AdbCore? = null
    fun current() = active
    fun core(context: Context): AdbCore = synchronized(this) {
        check(ConnectionBackend.selected.value == ConnectionBackend.ADB && !AdbCoordinator.switching.value)
        val app = context.applicationContext
        active ?: create(app).also { active = it; AdbCoreRegistry.install(it) }
    }
    private fun create(app: Context): AdbCore {
        val identity = AdbIdentitySource { ctx ->
            val saved = AdbIdentity.getOrCreate(ctx)
            dev.n2k02.adb.core.AdbIdentity(saved.privateKey, saved.certificate)
        }
        lateinit var adb: AdbCore
        val hooks = object : AdbHostHooks {
            override suspend fun onRestoreAfterRestartChanged(enabled: Boolean) {
                val pkg = app.packageName
                val granted = app.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") ==
                    PackageManager.PERMISSION_GRANTED
                if (enabled == granted) return
                val action = if (enabled) "grant" else "revoke"
                adb.execVerified("pm $action $pkg android.permission.WRITE_SECURE_SETTINGS", 10_000)
            }
        }
        adb = AdbCore(LibAdbWire(app, identity, "McpAdbAndroidLogger"), Choices(app),
            LocalAdbDiscovery(app), hooks)
        return adb
    }
    suspend fun shutdown() {
        val previous = synchronized(this) { active.also { active = null } }
        previous?.let { AdbCoreRegistry.uninstall(it); it.quit() }
    }
    private class Choices(private val app: Context) : AdbPreferenceStore {
        private val p = app.getSharedPreferences("mcp_logger_native_adb", Context.MODE_PRIVATE)
        override fun enabled(option: AdbOption) = when (option) {
            AdbOption.WATCHDOG -> AdbRecoverySettings.watchdog(app)
            AdbOption.START_ON_BOOT -> AdbRecoverySettings.startOnBoot(app)
            else -> p.getBoolean(option.name, option != AdbOption.RESTORE_AFTER_RESTART)
        }
        override fun setEnabled(option: AdbOption, enabled: Boolean) {
            when (option) {
                AdbOption.WATCHDOG -> {
                    AdbRecoverySettings.setWatchdog(app, enabled)
                    if (enabled) RecoveryWork.schedule(app) else RecoveryWork.cancel(app)
                }
                AdbOption.START_ON_BOOT -> AdbRecoverySettings.setStartOnBoot(app, enabled)
                else -> p.edit().putBoolean(option.name, enabled).apply()
            }
        }
        override fun manuallyStopped() = AdbRecoverySettings.manuallyQuit(app) || p.getBoolean("stopped", false)
        override fun setManuallyStopped(stopped: Boolean) { p.edit().putBoolean("stopped", stopped).commit() }
        private fun boot() = runCatching {
            android.provider.Settings.Global.getInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
        override fun lastTlsPort(): Int? = p.getInt("port", -1).takeIf {
            it in 1..65535 && boot() >= 0 && p.getInt("boot", -1) == boot()
        }
        override fun setLastTlsPort(port: Int) {
            p.edit().putInt("port", port).putInt("boot", boot()).apply()
        }
        override fun lastVerifiedAt() = p.getLong("verified_at", 0L)
        override fun setLastVerifiedAt(timeMs: Long) { p.edit().putLong("verified_at", timeMs).apply() }
        override fun wasAuthorized() = p.getBoolean("authorized", false)
        override fun setAuthorized() { p.edit().putBoolean("authorized", true).apply() }
    }
}
