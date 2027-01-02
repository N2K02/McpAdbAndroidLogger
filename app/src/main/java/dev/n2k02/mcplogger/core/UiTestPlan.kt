package dev.n2k02.mcplogger.core

import org.json.JSONArray
import org.json.JSONObject

/** Explicit bounded test plan. Selectors are data, never commands; ambiguity fails closed. */
internal object UiTestPlan {
    val mutations=setOf("click","long_click","scroll_forward","scroll_backward")
    private val checks=setOf("assert_visible","assert_checked","assert_unchecked","assert_enabled","assert_disabled","wait_visible")
    data class Step(val operation: String,val selectorType: String,val selectorValue: String)
    fun parse(array: JSONArray?): List<Step>? {
        if(array==null || array.length() !in 1..8) return null
        val result=mutableListOf<Step>()
        for(i in 0 until array.length()) {
            val row=array.optJSONObject(i) ?: return null
            if(row.keys().asSequence().toSet()!=setOf("operation","selector_type","selector_value") ||
                row.keys().asSequence().any { row.opt(it) !is String }) return null
            val operation=row.optString("operation")
            val type=row.optString("selector_type")
            val value=row.optString("selector_value")
            if(operation !in mutations+checks || type !in setOf("resource_id","text","description") ||
                value.length !in 1..160 || value.isBlank() || value.any { it.isISOControl() }) return null
            result.add(Step(operation,type,value))
        }
        // A successful Android action alone is not a passed functional test.
        if(result.any { it.operation in mutations } && !result.last().operation.startsWith("assert_")) return null
        return result
    }
    fun matches(components: JSONArray?,step: Step): List<JSONObject> =
        if(components==null) emptyList() else (0 until components.length()).mapNotNull { components.optJSONObject(it) }
            .filter { it.optString(step.selectorType)==step.selectorValue }
    fun assertion(row: JSONObject, operation: String): Boolean = when(operation) {
        "assert_visible","wait_visible" -> true
        "assert_checked" -> row.optBoolean("checkable") && row.optBoolean("checked")
        "assert_unchecked" -> row.optBoolean("checkable") && row.has("checked") && !row.optBoolean("checked")
        "assert_enabled" -> row.optBoolean("enabled")
        "assert_disabled" -> row.has("enabled") && !row.optBoolean("enabled")
        else -> false
    }
}
