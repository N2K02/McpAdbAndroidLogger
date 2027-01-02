package dev.n2k02.mcplogger.core

import org.junit.Assert.*
import org.junit.Test

class UiAutomationPolicyTest {
    @Test fun sameSignerAndScope() {
        assertTrue(UiAutomationPolicy.permitted("com.example.app",true,false,"com.example.logger"))
        assertFalse(UiAutomationPolicy.permitted("com.example.app",false,false,"com.example.logger"))
        assertFalse(UiAutomationPolicy.permitted("com.example.app",true,true,"com.example.logger"))
        assertFalse(UiAutomationPolicy.permitted("com.example.logger",true,false,"com.example.logger"))
        assertFalse(UiAutomationPolicy.permitted("dev.n2k02.localadb",true,false,"com.example.logger"))
        assertFalse(UiAutomationPolicy.node("0;input"))
        assertTrue(UiAutomationPolicy.node("0.1.2"))
    }
    @Test fun inputIsBoundedAndNoControlCharacters() {
        assertTrue(UiAutomationPolicy.testText("Synthetic search"))
        assertFalse(UiAutomationPolicy.testText(" "))
        assertFalse(UiAutomationPolicy.testText("a".repeat(121)))
        assertFalse(UiAutomationPolicy.testText("one\ntwo"))
    }
    @Test fun screenshotContentIsSeparateFromMetadata() {
        val result=LocalMcpProtocol.uiImageResult(org.json.JSONObject().put("status","observed"),"YWJj")
        val content=result.getJSONArray("content")
        assertEquals("text",content.getJSONObject(0).getString("type"))
        assertEquals("image",content.getJSONObject(1).getString("type"))
        assertEquals("image/jpeg",content.getJSONObject(1).getString("mimeType"))
        assertEquals(1,LocalMcpProtocol.uiImageResult(org.json.JSONObject(),"a".repeat(400001)).getJSONArray("content").length())
    }
    @Test fun snapshotIsSingleUseFreshAndSessionBound() {
        val proof=UiObservationProof()
        val id=proof.issue("a","screen1",10)
        assertFalse(proof.consume("b",id,"screen1",20))
        assertTrue(proof.consume("a",id,"screen1",20))
        assertFalse(proof.consume("a",id,"screen1",21))
        val changed=proof.issue("a","screen1",30)
        assertFalse(proof.consume("a",changed,"screen2",31))
        assertFalse(proof.consume("a",changed,"screen1",32))
        val expired=proof.issue("a","screen1",40)
        assertFalse(proof.consume("a",expired,"screen1",15041))
    }
}
