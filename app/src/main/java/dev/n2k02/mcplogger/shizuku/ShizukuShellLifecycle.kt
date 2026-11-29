package dev.n2k02.mcplogger.shizuku

/** Serialize command starts with service shutdown; stop all owned children on destroy. */
internal class ShizukuShellLifecycle<T : Any>(private val stop: (T) -> Unit) {
    private val lock = Any()
    private val active = mutableSetOf<T>()
    private var destroyed = false

    fun start(create: () -> T): T = synchronized(lock) {
        check(!destroyed) { "Shizuku shell service destroyed" }
        create().also { active.add(it) }
    }

    fun finish(child: T) = synchronized(lock) {
        if (active.remove(child)) runCatching { stop(child) }
        Unit
    }

    fun destroy() = synchronized(lock) {
        destroyed = true
        active.forEach { runCatching { stop(it) } }
        active.clear()
    }
}
