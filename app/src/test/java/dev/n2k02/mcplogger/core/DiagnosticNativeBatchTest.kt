package dev.n2k02.mcplogger.core

import java.lang.management.ManagementFactory
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.random.Random

/** Synthetic-only parity and full-entrypoint performance, including JNI copy
 * and Kotlin materialization/validation. Allocation excludes native scratch. */
class DiagnosticNativeBatchTest {
    private val base=1_800_000_000_000L
    private val app="com.example.synthetic"
    private val uidMap=mapOf(app to "10100")
    private val bt="9,0,l,bt,1,900000,500000,900000,500000,1800000000000,800000,500000\n"
    private fun requireHost(){
        if(System.getenv("N2K02_VERIFY_RUST_HOST")=="1")assertTrue(NativeLogRows.available)
        else assumeTrue(NativeLogRows.available)
    }
    @Test fun thermalPeakParityAndRejection() {
        requireHost()
        val random = Random(193)
        for (n in listOf(1, 16, 128, 2048)) {
            val input = LongArray(n * 2)
            val expected = DoubleArray(4)
            repeat(n) { i ->
                val kind = random.nextInt(4)
                val value = random.nextDouble(0.1, 180.0)
                input[i*2] = kind.toLong()
                input[i*2+1] = value.toRawBits()
                expected[kind] = maxOf(expected[kind], value)
            }
            assertArrayEquals(LongArray(4) { expected[it].toRawBits() }, NativeLogRows.thermalPeaks(input))
        }
        assertNull(NativeLogRows.thermalPeaks(longArrayOf(1, Double.NaN.toRawBits())))
        assertNull(NativeLogRows.thermalPeaks(longArrayOf(4, 32.0.toRawBits())))
        assertNull(NativeLogRows.thermalPeaks(LongArray(4098)))
    }

    @Test fun nativeTrendUsesLatestNinetyFramesAndRejectsSingleBursts() {
        requireHost()
        fun report(middle: Int, last: Int, gap: Boolean = false): org.json.JSONObject {
            val raw = buildString {
                appendLine("Flags,IntendedVsync,FrameCompleted")
                for (i in -15 until 90) {
                    val start = (i + 16) * 40_000_000L + if (gap && i >= 45) 2_000_000_000L else 0L
                    val slow = i < 0 || i in 30 until 30 + middle || i in 60 until 60 + last
                    val end = start + if (slow) 30_000_000L else 10_000_000L
                    appendLine("0,$start,$end")
                }
            }
            return PerformanceDiagnostics.parseFrames(raw, "com.example.test")
        }
        val trend = report(6,12).getJSONObject("frame_trend")
        assertEquals("[0,6,12]", trend.getJSONArray("slow_counts").toString())
        assertTrue(trend.getBoolean("slow_share_increased"))
        assertFalse(report(30,5).getJSONObject("frame_trend").getBoolean("slow_share_increased"))
        assertTrue(report(30,30,true).isNull("frame_trend"))
    }

    private fun row(i:Int,time:Long,tag:String,message:String,pid:String,uid:String)=
        LogEvent(i.toLong(),time,uid,pid,"E",tag,message,"synthetic raw only")
    private fun incidentRows(n:Int, markers:Int):List<LogEvent> {
        val spacing=(n/markers).coerceAtLeast(4)
        return (0 until n).map{i->
            val phase=i%spacing
            when(phase){
                0 -> row(i,base+i*25L,"AndroidRuntime","FATAL EXCEPTION: synthetic","42","u0_a100")
                1 -> row(i,base+i*25L,"AndroidRuntime","Process: $app, PID: 42","42","10100")
                2 -> row(i,base+i*25L,"AndroidRuntime","java.lang.IllegalStateException: token=madeup","42","10100")
                3 -> row(i,base+i*25L,"AndroidRuntime","    at $app.Test.run(Example.kt:13)","42","u0_a100")
                else -> row(i,base+i*25L,"Synthetic","noise",if(i%3==0)"42" else (60+i%12).toString(),
                    if(i%5==0)"u0_i2" else "10100")
            }
        }
    }

    @Test fun actualJniCorrelationAndCompleteStructuredEvidenceParity(){
        requireHost()
        val rng=Random(51)
        repeat(80){case->
            val rows=incidentRows(256+case*21,4+case%45).mapIndexed{i,e->
                if(i%11==0&&i%7!=0)e.copy(uid=listOf("10100","u0_a100","shell","2000","u0_i2","invalid").random(rng),
                    pid=listOf("42","042","99","bad").random(rng))
                else e
            }.let{if(case%2==0)it.shuffled(rng) else it}
            val expected=IncidentEvidence.collect(rows,uidMap,base+80_000,"synthetic_fixture",preferNative=false)
            NativeLogRows.incidentContextConfirmed.set(false)
            val actual=IncidentEvidence.collect(rows,uidMap,base+80_000,"synthetic_fixture",preferNative=true)
            assertEquals(expected.map{it.toString()},actual.map{it.toString()})
            assertFalse(actual.toString().contains("madeup"))
            if(case==79)assertTrue("Full native context path not exercised",NativeLogRows.incidentContextConfirmed.get())
        }
    }

    @Test fun contextRequiresExactNearestIdentityAndValidCounts(){
        requireHost()
        val rows=listOf(
            row(1,0,"AndroidRuntime","FATAL EXCEPTION: synthetic","42","u0_a100"),
            row(2,1,"AndroidRuntime","different pid","042","10100"),
            row(3,2,"Other","same process","42","10100"),
            row(4,3,"AndroidRuntime","FATAL EXCEPTION: next","42","10100"),
            row(5,4,"AndroidRuntime","next exception","42","10100"),
            row(6,5,"Other","other identity","42","u0_i2"),
            row(7,2005,"Other","past window","42","10100"))
        val markers=arrayOf("java_crash",null,null,"java_crash",null,null,null)
        val plan=IncidentContextPlan.build(rows,markers)!!
        assertEquals(listOf(rows[2]),plan.context(0))
        assertEquals(listOf(rows[4]),plan.context(3))
        assertNull(IncidentContextPlan.build(rows,markers){keys,times->
            NativeLogRows.incidentContext(keys,times)!!.also{it[0]=4} // jump across later fatal
        })
        val incomplete=IncidentContextPlan.build(rows,markers){keys,times->
            NativeLogRows.incidentContext(keys,times)!!.also{it[1]=0}
        }!!
        assertNull(incomplete.context(0)) // incomplete count must use managed fallback
        assertNull(NativeLogRows.incidentContext(intArrayOf(3,1),longArrayOf(0)))
        assertNull(NativeLogRows.incidentContext(intArrayOf(1,1,1,0),longArrayOf(2,1)))
        assertNull(NativeLogRows.incidentContext(intArrayOf(1,4),longArrayOf(0)))
        assertNull(NativeLogRows.incidentContext(IntArray(4002),LongArray(2001)))
    }

    @Test fun strictAggregateNativeParityWithMalformedResetDuplicateAndLimits(){
        requireHost()
        val rng=Random(94)
        repeat(400){case->
            val rows=buildString {
                append(bt)
                repeat(case%55+1){i->append("9,${10000+i},l,awl,${rng.nextLong(0,1_000_000)},0\n")}
                when(case%9){
                    0->append("9,10000,l,awl,3,0\n") // duplicate
                    1->append("9,10000,l,awl,999999999999999999999,0\n")
                    2->append("9,10000,l,wl,private tag,0\n")
                    3->append("9,+20000,l,awl,+12,0\r\n")
                    4->append("9,20000,l,awl,١,0\n")
                }
            }
            val expected=LocalHealthPolicy.parseWakeManaged(rows)
            assertEquals(expected,LocalHealthPolicy.parseWake(rows))
            if(expected!=null && rows.all{it.code<=127}){
                val parsed=BatteryAggregate.parse(rows,true)
                assertNotNull(parsed)
                assertEquals(expected.partial,parsed!!.partial)
                assertEquals(expected.battery,parsed.battery)
                assertEquals(expected.off,parsed.off)
                assertEquals(expected.epoch,parsed.epoch)
            }
        }
        assertNull(BatteryAggregate.decode(longArrayOf(1,2,3,4),true))
        assertNull(BatteryAggregate.decode(longArrayOf(9,1,1,10100,4,10100,8),true))
        assertNull(BatteryAggregate.decode(longArrayOf(9,0,1,10100,4),false))
        assertNull(NativeLogRows.batteryAggregate("0".repeat(524_289),false))
        assertNull(NativeLogRows.batteryAggregate("9,1,l,awl,3,0",true))
    }

    private fun checkin(count:Int):String=buildString{
        append(bt)
        repeat(count){i->
            val uid=10000+i
            append("9,$uid,l,awl,${i*12},0\n")
            if(i%3==0)append("9,0,i,uid,$uid,com.example.synthetic$i\n")
            if(i%4==0)append("9,$uid,l,pwi,uid,1.25,0,0.5,0\n")
            if(i%5==0)append("9,$uid,l,cpu,12,15,0\n")
            if(i%7==0)append("9,$uid,l,awl,${i*18},0\n")
        }
    }
    @Test fun wholeOnDemandCheckinPreservesOtherFieldsInsertionOrderAndLastUnknown(){
        requireHost()
        for(n in listOf(1,17,64,512,1500)){
            for(extra in listOf("", "9,0,l,bt,0,bad,0,0,0,0,-1,0\n",
                "9,10000,l,awl,9223372036854775808,0\n", "9,10001,l,awl,١,0\n",
                "9,10001,l,awl,2,0\r\n9,10002,l,awl,2,0\r", "9,10000,l,cpu,3,4,0\n")){
                val input=checkin(n)+extra
                val expected=DeviceDiagnostics.parseCheckin(input,false)
                val actual=DeviceDiagnostics.parseCheckin(input,true)
                assertEquals(expected,actual)
                assertEquals(expected.partialWakelockMs.keys.toList(),actual.partialWakelockMs.keys.toList())
            }
        }
    }

    private fun psi(n:Int,seed:Int):String{
        val rng=Random(seed)
        val kinds=listOf("psi.mem.some","psi.mem.full","psi.cpu.some","psi.cpu.full","psi.io.some","psi.io.full")
        val rows=(0 until n).map{i->
            val k=i%6;val step=i/6
            val track=if(seed%11==0&&i==18)200+k else k+1
            val timestamp=1_000_000_000L+step*350_000_000L
            val value=step.toDouble()*4_000_000+k
            "${kinds[k]},$track,$timestamp,${if(seed%7==0&&i==18)-1.0 else value}"
        }
        return rows.shuffled(rng).joinToString("\n")
    }
    @Test fun psiTrackReductionFullResultParityWithMalformedRowsAndMixedTracks(){
        requireHost()
        repeat(250){case->
            val raw=psi(10+case%91,case)+"\n\"psi.mem.some\",1,1,NaN\nnot-a-track,1,1,0"
            assertEquals(PressureDiagnostics.parseTrace(raw,false).toString(),PressureDiagnostics.parseTrace(raw,true).toString())
        }
        assertNull(NativeLogRows.pressureReduce(longArrayOf(1,2,3)))
        assertNull(NativeLogRows.pressureReduce(longArrayOf(6,1,1,0)))
        assertNull(NativeLogRows.pressureReduce(longArrayOf(1,1,1,Double.NaN.toBits())))
        assertNull(NativeLogRows.pressureReduce(LongArray(404)))
    }

    private data class Measure(val wall:Long,val cpu:Long,val allocated:Long)
    @Test fun benchmarkCompleteDiagnosticEntries(){
        requireHost()
        val thread=ManagementFactory.getThreadMXBean()
        if(thread.isCurrentThreadCpuTimeSupported)thread.isThreadCpuTimeEnabled=true
        val alloc=(thread as? com.sun.management.ThreadMXBean)?.takeIf{it.isThreadAllocatedMemorySupported}
        if(alloc!=null&&!alloc.isThreadAllocatedMemoryEnabled)alloc.isThreadAllocatedMemoryEnabled=true
        val id=Thread.currentThread().id
        fun timed(action:()->Any):Pair<Any,Measure>{
            val heap=alloc?.getThreadAllocatedBytes(id)?:-1
            val cpu=thread.currentThreadCpuTime;val start=System.nanoTime()
            val res=action()
            return res to Measure(System.nanoTime()-start,
                if(cpu<0)-1 else thread.currentThreadCpuTime-cpu,
                if(heap<0)-1 else alloc!!.getThreadAllocatedBytes(id)-heap)
        }
        fun bench(label:String,old:()->Any,new:()->Any){
            val a=mutableListOf<Measure>();val b=mutableListOf<Measure>()
            repeat(64){i->
                val x:Pair<Any,Measure>;val y:Pair<Any,Measure>
                if(i%2==0){x=timed(old);y=timed(new)}else{y=timed(new);x=timed(old)}
                assertEquals(x.first.toString(),y.first.toString())
                if(i>=16){a+=x.second;b+=y.second}
            }
            fun report(samples:List<Measure>)=listOf(samples.map{it.wall}.sorted()[24]/1000,
                samples.map{it.cpu}.sorted()[24]/1000,samples.map{it.allocated}.sorted()[24])
            println("Logger diagnostics full entry $label median wall_us/cpu_us/JVM_alloc_B managed=${report(a)} rust=${report(b)}")
        }
        for(markers in listOf(4,32,100)){
            val rows=incidentRows(2000,markers)
            bench("incident rows=2000 markers=$markers",
                {IncidentEvidence.collect(rows,uidMap,base+60_000,"synthetic_fixture",preferNative=false)},
                {IncidentEvidence.collect(rows,uidMap,base+60_000,"synthetic_fixture",preferNative=true)})
        }
        for(count in listOf(500,1800)){
            val data=checkin(count)
            bench("on-demand checkin rows=$count",{DeviceDiagnostics.parseCheckin(data,false)},{DeviceDiagnostics.parseCheckin(data,true)})
        }
        val wake=bt+(1..512).joinToString(""){"9,${10000+it},l,awl,${it*100},0\n"}
        bench("strict health 512 UIDs",{LocalHealthPolicy.parseWakeManaged(wake)!!},{LocalHealthPolicy.parseWake(wake)!!})
        val trace=psi(100,1)
        bench("PSI 100 sample rows",{PressureDiagnostics.parseTrace(trace,false)},{PressureDiagnostics.parseTrace(trace,true)})
    }
}
