package dev.n2k02.mcplogger.core

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.json.JSONObject

/** Local-only, bounded observations. Nothing wakes the device or starts a connection.
 * Only in-memory baselines are retained; changes in power/screen state invalidate them.
 * This never uses the remote diagnostics' shared baseline or uploads data. */
internal class LocalHealthMonitor(
    private val context:Context,
    private val enabled:()->Boolean,
    private val shell:suspend (String,Long)->String?,
    private val alert:()->Unit,
) {
    private val generation=AtomicLong()
    private val receiver=object:BroadcastReceiver(){
        override fun onReceive(c:Context?,intent:Intent?){generation.incrementAndGet()}
    }
    private data class Sample(val wall:Long,val elapsed:Long,val uptime:Long,val gen:Long,
        val idle:Boolean,val battery:Long?,val memory:Long?,val cpu:LocalHealthPolicy.Cpu?)
    private data class WakeSample(val sample:Sample,val stats:LocalHealthPolicy.Wake)
    private var previous:Sample?=null
    private var wake:WakeSample?=null
    private var lastWakeAttempt:Long?=null

    suspend fun run(){
        val filter=IntentFilter().apply{
            addAction(Intent.ACTION_SCREEN_ON);addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_POWER_CONNECTED);addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        val registered=runCatching{
            if(Build.VERSION.SDK_INT>=33)context.registerReceiver(receiver,filter,Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("DEPRECATION") context.registerReceiver(receiver,filter)
        }.isSuccess
        try{
            // Stagger behind the existing crash scan to avoid competing for the read lock.
            delay(10_000L)
            while(currentCoroutineContext().isActive&&enabled()){
                try{
                    if(IncidentArchiveDevice.reserveHealthAttempt(context,System.currentTimeMillis())){
                        observe(registered)
                    }
                }catch(cancelled:CancellationException){throw cancelled}
                catch(_:Exception){previous=null;wake=null}
                delay(LocalHealthPolicy.INTERVAL)
            }
        }finally{
            previous=null;wake=null
            if(registered)runCatching{context.unregisterReceiver(receiver)}
        }
    }

    private fun batteryLevel():Long? {
        val intent=context.registerReceiver(null,IntentFilter(Intent.ACTION_BATTERY_CHANGED))?:return null
        val plugged=intent.getIntExtra(BatteryManager.EXTRA_PLUGGED,-1)
        val status=intent.getIntExtra(BatteryManager.EXTRA_STATUS,-1)
        val level=intent.getIntExtra(BatteryManager.EXTRA_LEVEL,-1)
        val scale=intent.getIntExtra(BatteryManager.EXTRA_SCALE,0)
        if(plugged!=0||status!=BatteryManager.BATTERY_STATUS_DISCHARGING||
            scale<=0||level !in 0..scale)return null
        return level.toLong()*10_000/scale
    }

    private fun ramPercent():Long?{
        val manager=context.getSystemService(ActivityManager::class.java)?:return null
        val info=ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        if(info.totalMem<=0||info.availMem !in 0..info.totalMem)return null
        return (info.availMem.toDouble()*100/info.totalMem).toLong()
    }

    private suspend fun sample(registered:Boolean):Sample{
        val gen=generation.get()
        val power=context.getSystemService(PowerManager::class.java)
        val level=batteryLevel()
        val idle=registered&&power?.isInteractive==false&&level!=null
        val memory=ramPercent()
        val cpu=if(idle&&enabled())shell("head -n 1 /proc/stat",2_000L)?.let(LocalHealthPolicy::parseCpu) else null
        val unchanged=gen==generation.get()
        val idleConfirmed=idle&&unchanged&&power?.isInteractive==false&&batteryLevel()!=null
        return Sample(System.currentTimeMillis(),SystemClock.elapsedRealtime(),SystemClock.uptimeMillis(),
            gen,idleConfirmed,if(idleConfirmed)level else null,memory,if(idleConfirmed)cpu else null)
    }

    private fun idleWindow(a:Sample,b:Sample)=LocalHealthPolicy.continuousIdle(a.idle,b.idle,a.gen,b.gen,generation.get())

    private suspend fun readWake(s:Sample):WakeSample?{
        if(!enabled()||!s.idle||s.gen!=generation.get())return null
        val raw=shell("dumpsys batterystats --charged --checkin | grep -E ',(awl|bt),' | head -c 65537; echo __LOCAL_HEALTH_END__",8_000L)?:return null
        if(!raw.trimEnd().endsWith("__LOCAL_HEALTH_END__")||s.gen!=generation.get()||!enabled())return null
        val stats=LocalHealthPolicy.parseWake(raw.substringBeforeLast("__LOCAL_HEALTH_END__"))?:return null
        return WakeSample(s.copy(wall=System.currentTimeMillis(),elapsed=SystemClock.elapsedRealtime()),stats)
    }

    private fun save(kind:LocalHealthPolicy.Kind,start:Sample,end:Sample,health:JSONObject){
        if(!enabled()||end.wall<start.wall)return
        val added=IncidentArchiveDevice.captureLocalHealth(context,kind,end.wall,start.wall,health)
        if(added>0)alert()
    }

    private suspend fun observe(registered:Boolean){
        if(!enabled())return
        val next=sample(registered)
        if(!enabled())return
        val before=previous
        previous=next
        if(before==null)return
        val ms=next.elapsed-before.elapsed
        if(ms !in LocalHealthPolicy.INTERVAL..LocalHealthPolicy.MAX_WINDOW||next.wall<before.wall){
            wake=null;return
        }
        val idle=idleWindow(before,next)
        val v=LongArray(10){-1}
        v[0]=ms
        if(idle){
            v[1]=(before.battery?:-1)-(next.battery?:-1)
            LocalHealthPolicy.cpuDelta(before.cpu,next.cpu)?.let{v[2]=it.first;v[3]=it.second}
            v[4]=next.uptime-before.uptime
        }
        v[5]=before.memory?:-1
        v[6]=next.memory?:-1
        val flags=LocalHealthPolicy.flags(v)
        if(flags and 1!=0&&idleWindow(before,next))save(LocalHealthPolicy.Kind.BATTERY,before,next,
            JSONObject().put("observation_ms",ms).put("battery_drop_percent",v[1]/100.0)
                .put("battery_percent_per_hour",v[1]*36_000.0/ms)
                .put("battery_level_percent",(next.battery?:0)/100.0))
        if(flags and 2!=0&&idleWindow(before,next))save(LocalHealthPolicy.Kind.CPU,before,next,
            JSONObject().put("observation_ms",ms).put("device_cpu_busy_percent",v[2]*100.0/v[3])
                .put("device_awake_ms",v[4]))
        if(flags and 4!=0)save(LocalHealthPolicy.Kind.MEMORY,before,next,
            JSONObject().put("observation_ms",ms).put("device_ram_start_percent",v[5])
                .put("device_available_ram_percent",v[6]))

        // Only a suspicious idle window arms a single follow-up aggregate
        // wakelock observation. No repeated expensive checkin on healthy phones.
        val pending=wake
        wake=null
        if(pending!=null&&idleWindow(pending.sample,next)){
            val end=readWake(next)
            if(end!=null&&idleWindow(pending.sample,end.sample)){
                val elapsed=end.sample.elapsed-pending.sample.elapsed
                val delta=LocalHealthPolicy.wakeDelta(pending.stats,end.stats,elapsed)
                if(delta!=null){
                    val w=LongArray(10){-1}
                    w[0]=elapsed;w[7]=delta[0];w[8]=delta[1];w[9]=delta[2]
                    if(LocalHealthPolicy.flags(w) and 8!=0&&idleWindow(pending.sample,end.sample))
                        save(LocalHealthPolicy.Kind.WAKELOCK,pending.sample,end.sample,JSONObject()
                            .put("observation_ms",elapsed).put("max_uid_partial_wakelock_ms",delta[0])
                            .put("screen_off_observed_ms",delta[1]).put("on_battery_observed_ms",delta[2]))
                }
            }
        }else if(flags and 3!=0&&idleWindow(before,next)&&
            LocalHealthPolicy.cooldownAllowed(lastWakeAttempt?:0,next.elapsed)){
            lastWakeAttempt=next.elapsed
            wake=readWake(next)
        }
    }
}
