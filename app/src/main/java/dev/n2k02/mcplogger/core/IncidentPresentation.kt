package dev.n2k02.mcplogger.core

import org.json.JSONObject

/** Plain language only; technical evidence remains in the authenticated report. */
internal object IncidentPresentation {
    fun summary(kind:String,signature:String):String = when(kind){
        "java_crash" -> "The app stopped unexpectedly."
        "native_crash" -> "A low-level component stopped unexpectedly."
        "anr" -> "The app stopped responding."
        else -> when(signature){
            "device_battery_drain" -> "Battery drained faster than expected."
            "device_cpu_activity" -> "The device stayed busy while the screen was off."
            "device_memory_pressure" -> "The device was running low on memory."
            "device_partial_wakelock" -> "Background activity kept the device awake."
            else -> if(signature.startsWith("device_thermal_severity_")) "The device became unusually hot."
                else "A device health check was saved."
        }
    }
    fun evidenceLabel(evidence:JSONObject):String {
        if(evidence.optString("kind")=="health")return "Device measurements saved"
        val known=!evidence.isNull("package_name")
        val frames=(evidence.optJSONArray("app_frames")?.length()?:0)+(evidence.optJSONArray("native_frames")?.length()?:0)
        return when {
            !known -> "Limited evidence · app not identified"
            frames>0 -> "App and diagnostic stack saved"
            evidence.optString("kind")=="anr" -> "App identified · freeze recorded"
            else -> "App identified · stack unavailable"
        }
    }
}
