package dev.n2k02.mcplogger.shizuku

import android.os.Binder
import android.os.Parcel
import android.os.Process
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** Code executes inside the authorized Shizuku user-service process (shell UID 2000). */
class ShizukuShellService : Binder() {
    private val lifecycle = ShizukuShellLifecycle<java.lang.Process> { it.destroyForcibly() }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == TRANSACTION_DESTROY) {
            // Shizuku unbind(remove=true) calls this reserved transaction.
            check(Process.myUid() == Process.SHELL_UID && Binder.getCallingUid() == Process.SHELL_UID) {
                "Unauthorized user service shutdown"
            }
            lifecycle.destroy()
            reply?.writeNoException()
            kotlin.system.exitProcess(0)
        }
        if (code == TRANSACTION_DEPLOY) {
            data.enforceInterface(DESCRIPTOR)
            check(Process.myUid() == Process.SHELL_UID)
            val caller = Binder.getCallingUid()
            val owners = execute("pm list packages -U --user 0 dev.n2k02.mcplogger", 5000L)
            check(owners.lineSequence().any { it.trim() == "package:dev.n2k02.mcplogger uid:$caller" })
            val pkg = requireNotNull(data.readString())
            val length = data.readLong()
            val apk = android.os.ParcelFileDescriptor.CREATOR.createFromParcel(data)
            val result = apk.use { ApkInstallTransaction.install(pkg, length, it, lifecycle) }
            reply?.writeNoException()
            reply?.writeString(result)
            return true
        }
        if (code != TRANSACTION_EXEC) return super.onTransact(code, data, reply, flags)
        data.enforceInterface(DESCRIPTOR)
        check(Process.myUid() == Process.SHELL_UID) { "Non-shell Shizuku user service" }
        val command = requireNotNull(data.readString())
        require(command.length in 1..MAX_COMMAND_CHARS) { "Command rejected" }
        val timeout = data.readLong().coerceIn(1_000L, 120_000L)
        val output = execute(command, timeout)
        reply?.writeNoException()
        reply?.writeString(output)
        return true
    }

    private fun execute(command: String, timeout: Long): String {
        val process = lifecycle.start {
            ProcessBuilder("/system/bin/sh", "-c", command).redirectErrorStream(true).start()
        }
        try {
        process.outputStream.close()
        val bytes = ByteArrayOutputStream()
        val drain = Thread {
            runCatching {
                process.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val length = input.read(buffer)
                        if (length < 0) break
                        synchronized(bytes) {
                            if (bytes.size() < MAX_OUTPUT_BYTES)
                                bytes.write(buffer, 0, minOf(length, MAX_OUTPUT_BYTES - bytes.size()))
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            check(process.waitFor(timeout, TimeUnit.MILLISECONDS)) {
                "Shizuku command timed out"
            }
            drain.join(1_000L)
            return synchronized(bytes) { bytes.toString(Charsets.UTF_8.name()) }
        } finally {
            drain.interrupt()
        }
        } finally {
            lifecycle.finish(process)
        }
    }

    companion object {
        const val DESCRIPTOR = "dev.n2k02.mcplogger.shizuku.ShizukuShellService"
        const val TRANSACTION_DESTROY = 16777115
        const val TRANSACTION_EXEC = FIRST_CALL_TRANSACTION + 1
        const val TRANSACTION_DEPLOY = FIRST_CALL_TRANSACTION + 2
        const val MAX_COMMAND_CHARS = 16384
        const val MAX_OUTPUT_BYTES = 4 * 1024 * 1024
    }
}
