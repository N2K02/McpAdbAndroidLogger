package dev.n2k02.mcplogger.core

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class LocalHealthPolicyTest {
    @Test fun thresholdsAndUnavailableSignals(){
        val good=longArrayOf(900000,300,600,1000,225000,8,8,450000,900000,900000)
        assertEquals(15,LocalHealthPolicy.managed(good))
        assertEquals(15,LocalHealthPolicy.flags(good))
        assertEquals(0,LocalHealthPolicy.flags(longArrayOf(900000,299,599,1000,225000,8,9,449999,900000,900000)))
        assertEquals(0,LocalHealthPolicy.flags(LongArray(10){-1}))
        assertEquals(0,LocalHealthPolicy.flags(good.copyOf().also{it[0]=2_700_001}))
        assertEquals(0,LocalHealthPolicy.flags(longArrayOf(900000,Long.MAX_VALUE,Long.MAX_VALUE,Long.MAX_VALUE,Long.MAX_VALUE,-1,-1,Long.MAX_VALUE,Long.MAX_VALUE,Long.MAX_VALUE)))
    }
    @Test fun cpuCounterParsingAndReset(){
        val a=LocalHealthPolicy.parseCpu("cpu 100 20 30 500 50 10 5 1")!!
        val b=LocalHealthPolicy.parseCpu("cpu 200 20 30 540 50 10 5 1")!!
        assertEquals(100L to 140L,LocalHealthPolicy.cpuDelta(a,b))
        assertNull(LocalHealthPolicy.cpuDelta(b,a))
        assertNull(LocalHealthPolicy.parseCpu("Permission denied"))
        assertNull(LocalHealthPolicy.parseCpu("cpu 1 2 3 4 5 6 7 -1"))
    }
    @Test fun wakeCountersRequireSameEpochAndBothEndpoints(){
        val a=LocalHealthPolicy.Wake(mapOf(10100 to 1000L),1000,1000,100)
        val b=LocalHealthPolicy.Wake(mapOf(10100 to 451000L,10200 to 900000L),901000,901000,100)
        assertArrayEquals(longArrayOf(450000,900000,900000),LocalHealthPolicy.wakeDelta(a,b,900000))
        assertNull(LocalHealthPolicy.wakeDelta(a,b.copy(epoch=101),900000))
        assertNull(LocalHealthPolicy.wakeDelta(a,b.copy(partial=mapOf(10100 to 999L)),900000))
        assertNull(LocalHealthPolicy.wakeDelta(a,b.copy(partial=emptyMap()),900000))
        assertNull(LocalHealthPolicy.wakeDelta(a,b.copy(battery=999),900000))
        assertNull(LocalHealthPolicy.parseWake("truncated"))
        assertNull(LocalHealthPolicy.parseWake("x".repeat(65537)))
    }
    @Test fun onlyContinuousIdleWindowsAndStrictAggregateCounters(){
        assertTrue(LocalHealthPolicy.continuousIdle(true,true,4,4,4))
        assertFalse(LocalHealthPolicy.continuousIdle(true,true,4,5,5))
        assertFalse(LocalHealthPolicy.continuousIdle(true,true,4,4,5))
        assertFalse(LocalHealthPolicy.continuousIdle(true,false,4,4,4))
        val bt="9,0,l,bt,1,900000,500000,900000,500000,1800000000000,900000,500000\n"
        val awl="9,10100,l,awl,450000,200000\n"
        val w=LocalHealthPolicy.parseWake(bt+awl)!!
        assertEquals(450000L,w.partial[10100])
        assertEquals(900000L,w.off)
        assertNull(LocalHealthPolicy.parseWake(bt+awl+awl))
        assertNull(LocalHealthPolicy.parseWake(bt+awl+"9,10100,l,wl,private,0,0,0,0,0,0\n"))
        assertNull(LocalHealthPolicy.parseWake(awl))
    }
    @Test fun cooldownAndRandomizedNativeParity(){
        assertFalse(LocalHealthPolicy.cooldownAllowed(1000,999))
        assertFalse(LocalHealthPolicy.cooldownAllowed(1000,1001))
        assertTrue(LocalHealthPolicy.cooldownAllowed(1000,21601000))
        if(java.lang.Boolean.getBoolean("n2k02.native.required"))assertTrue(NativeLogRows.available)
        val r=Random(17)
        repeat(2000){
            val v=longArrayOf(r.nextLong(0,3_000_000),r.nextLong(-1,1000),r.nextLong(-1,1000),
                r.nextLong(-1,1000),r.nextLong(-1,3_000_000),r.nextLong(-1,100),r.nextLong(-1,100),
                r.nextLong(-1,3_000_000),r.nextLong(-1,3_000_000),r.nextLong(-1,3_000_000))
            val expected=LocalHealthPolicy.managed(v)
            if(NativeLogRows.available)assertEquals(expected,NativeLogRows.healthFlags(v))
            assertEquals(expected,LocalHealthPolicy.flags(v))
        }
    }
}
