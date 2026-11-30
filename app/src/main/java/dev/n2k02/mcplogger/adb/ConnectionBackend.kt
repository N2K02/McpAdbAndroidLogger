package dev.n2k02.mcplogger.adb

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ConnectionBackend(val title: String) {
    ADB("ADB"), SHIZUKU("Shizuku");
    companion object {
        private const val KEY = "connection_backend"
        private val choice = MutableStateFlow<ConnectionBackend?>(null)
        val selected = choice.asStateFlow()
        internal fun fromStored(value: String?) = entries.firstOrNull { it.name == value }
        internal fun initialSuggestion() = ADB
        private fun prefs(context: Context) = context.applicationContext
            .getSharedPreferences("mcp_logger_connection", Context.MODE_PRIVATE)
        @Synchronized internal fun initialize(context: Context) {
            choice.value = fromStored(prefs(context).getString(KEY, null))
        }
        @Synchronized internal fun save(context: Context, backend: ConnectionBackend): Boolean {
            if (!prefs(context).edit().putString(KEY, backend.name).commit()) return false
            choice.value = backend
            return true
        }
    }
}
