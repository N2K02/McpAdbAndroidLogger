package dev.n2k02.mcplogger.adb

import kotlinx.coroutines.CancellationException

/** All logcat and MCP shell commands use only the selected backend. */
object AdbTransport {
    val isConnected: Boolean get() = !AdbCoordinator.switching.value && when (ConnectionBackend.selected.value) {
        ConnectionBackend.ADB -> SharedAdbHostAdapter.current()?.state?.value?.connected == true
        ConnectionBackend.SHIZUKU -> ShizukuHostAdapter.current()?.state?.value?.connected == true
        null -> false
    }

    suspend fun exec(command: String, timeoutMs: Long = 15_000L): Result<String> =
        try {
            check(!AdbCoordinator.switching.value) { "Connection is changing" }
            val output = when (ConnectionBackend.selected.value) {
                ConnectionBackend.ADB -> checkNotNull(SharedAdbHostAdapter.current()).execVerified(command, timeoutMs)
                ConnectionBackend.SHIZUKU -> {
                    val session = checkNotNull(ShizukuHostAdapter.current())
                    session.execVerified(command, timeoutMs)
                }
                null -> error("Choose ADB or Shizuku first")
            }
            Result.success(output)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }

    suspend fun disconnect() {
        when (ConnectionBackend.selected.value) {
            ConnectionBackend.ADB -> SharedAdbHostAdapter.current()?.disconnectIdle()
            ConnectionBackend.SHIZUKU -> ShizukuHostAdapter.current()?.disconnectIdle()
            null -> Unit
        }
    }
}
