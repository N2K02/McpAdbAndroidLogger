package dev.n2k02.mcplogger

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.n2k02.mcplogger.core.LogEvent
import dev.n2k02.mcplogger.core.LogInsights
import dev.n2k02.mcplogger.core.NoiseMemory
import dev.n2k02.mcplogger.core.NativeLogRows
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val PREFS = "log_insights"
private const val KEY = "noise"
private val noiseReported = java.util.concurrent.atomic.AtomicBoolean(false)

private fun analyzeAndLearn(context: Context, logs: List<LogEvent>): LogInsights.Report {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val memory = NoiseMemory.decode(prefs.getString(KEY, null))
    val today = LocalDate.now().toEpochDay().toInt()
    val report = LogInsights.analyze(logs, memory.noise(today))
    val learned = memory.learn(report.shapes, today)
    if (NativeLogRows.noiseConfirmed.get() && noiseReported.compareAndSet(false,true))
        android.util.Log.i("LoggerRust", "Native noise cache batch active")
    if (learned != memory) prefs.edit().putString(KEY, learned.encode()).apply()
    return report
}

/** Appears by itself after a search. Tapping a finding shows its rows. */
@Composable
internal fun SmartLogSummary(logs: List<LogEvent>, onShow: (String) -> Unit) {
    val context = LocalContext.current.applicationContext
    val report by produceState<LogInsights.Report?>(null, logs) {
        value = if (logs.isEmpty()) null else withContext(Dispatchers.Default) { analyzeAndLearn(context, logs) }
    }
    val findings = report?.findings ?: return
    var expanded by remember { mutableStateOf(false) }
    Surface(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp),
        shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(Modifier.fillMaxWidth().clickable(enabled = findings.isNotEmpty()) { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Rounded.AutoAwesome, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Text(when (findings.size) {
                    0 -> "Smart summary: nothing unusual"
                    1 -> findings.first().title
                    else -> findings.first().title + " · " + (findings.size - 1) + " more"
                }, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, maxLines = 2)
                if (findings.isNotEmpty()) Icon(
                    if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    if (expanded) "Collapse smart summary" else "Expand smart summary", Modifier.size(18.dp))
            }
            if (expanded) findings.forEach { finding ->
                Column(Modifier.fillMaxWidth().clickable { expanded = false; onShow(finding.query) }
                    .padding(vertical = 6.dp)) {
                    Text(finding.title + if (finding.count > 1) " (" + finding.count + " times)" else "",
                        style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    finding.advice?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
