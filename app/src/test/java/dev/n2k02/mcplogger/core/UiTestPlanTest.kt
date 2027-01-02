package dev.n2k02.mcplogger.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UiTestPlanTest {
    private fun step(action: String, type: String="text", value: String="Example") =
        JSONObject().put("operation",action).put("selector_type",type).put("selector_value",value)
    @Test fun plansRequireBoundedExplicitAssertions() {
        assertNull(UiTestPlan.parse(JSONArray()))
        assertNull(UiTestPlan.parse(JSONArray().put(step("click"))))
        assertNotNull(UiTestPlan.parse(JSONArray().put(step("click")).put(step("assert_checked"))))
        assertNull(UiTestPlan.parse(JSONArray().put(step("shell"))))
        assertNull(UiTestPlan.parse(JSONArray().put(step("assert_visible","regex"))))
        assertNull(UiTestPlan.parse(JSONArray().put(step("assert_visible",value="a".repeat(161)))))
        assertNull(UiTestPlan.parse(JSONArray().put(step("assert_visible").put("unexpected",true))))
        assertNull(UiTestPlan.parse(JSONArray(List(9) { step("assert_visible") })))
    }
    @Test fun matchingIsExactAndCheckedRequiresCheckable() {
        val target=JSONObject().put("text","Example").put("checked",false).put("checkable",false)
        val plan=UiTestPlan.Step("assert_unchecked","text","Example")
        assertEquals(1,UiTestPlan.matches(JSONArray().put(target),plan).size)
        assertEquals(2,UiTestPlan.matches(JSONArray().put(target).put(target),plan).size)
        assertFalse(UiTestPlan.assertion(target,"assert_unchecked"))
        target.put("checkable",true)
        assertTrue(UiTestPlan.assertion(target,"assert_unchecked"))
        assertFalse(UiTestPlan.assertion(target,"assert_checked"))
    }
}
