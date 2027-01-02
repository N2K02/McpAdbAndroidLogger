package dev.n2k02.mcplogger.shizuku

import android.os.ParcelFileDescriptor
import android.system.Os
import dev.n2k02.mcplogger.core.DeploymentPolicy
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** Fixed argument vectors; no remote shell strings, uninstall, downgrade or data clearing. */
internal object ApkInstallTransaction {
    fun install(pkg: String, size: Long, fd: ParcelFileDescriptor, lifecycle: ShizukuShellLifecycle<java.lang.Process>): String {
        require(DeploymentPolicy.allowedPackage(pkg) && size in 1..DeploymentPolicy.MAX_BYTES)
        check(Os.fstat(fd.fileDescriptor).st_size == size)
        var session: String? = null
        var stopped = false
        fun cmd(vararg args: String) = run(lifecycle, args.toList())
        try {
            val created = cmd("/system/bin/pm","install-create","-r","--user","0","--pkg",pkg)
            val id = Regex("\\[([0-9]+)\\]").find(created)?.groupValues?.get(1) ?: error("Install session unavailable")
            session = id
            val write = run(lifecycle,listOf("/system/bin/pm","install-write","-S",size.toString(),id,"base.apk","-"),fd,size)
            check(write.trim().startsWith("Success"))
            cmd("/system/bin/am","force-stop","--user","0",pkg)
            stopped = true
            val result = cmd("/system/bin/pm","install-commit",id)
            check(result.trim().startsWith("Success"))
            session = null
            return "installed"
        } catch (_: Exception) {
            return if (stopped) "install_failed_after_stop" else "install_failed"
        } finally {
            session?.let { runCatching { cmd("/system/bin/pm","install-abandon",it) } }
        }
    }
    private fun run(lifecycle: ShizukuShellLifecycle<java.lang.Process>, args: List<String>, fd: ParcelFileDescriptor? = null, size: Long = 0): String {
        val p = lifecycle.start { ProcessBuilder(args).redirectErrorStream(true).start() }
        val bytes = ByteArrayOutputStream()
        val drain = Thread {
            runCatching { p.inputStream.use { input ->
                val b = ByteArray(4096)
                while (true) { val n = input.read(b); if (n < 0) break
                    if (bytes.size() < 8192) bytes.write(b,0,minOf(n,8192-bytes.size()))
                }
            } }
        }.apply { isDaemon = true; start() }
        val timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
        val deadline = timer.schedule({ p.destroyForcibly() },120,TimeUnit.SECONDS)
        try {
            p.outputStream.use { out ->
                if (fd != null) ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(fd.fileDescriptor)).use { input ->
                    var left = size; val b = ByteArray(65536)
                    while (left > 0) { val n = input.read(b,0,minOf(left,b.size.toLong()).toInt()); check(n > 0); out.write(b,0,n); left -= n }
                }
            }
            check(p.waitFor(120,TimeUnit.SECONDS) && p.exitValue() == 0)
            drain.join(2000)
            check(!drain.isAlive)
            return bytes.toString(Charsets.UTF_8.name())
        } finally { deadline.cancel(false); timer.shutdownNow(); lifecycle.finish(p) }
    }
}
