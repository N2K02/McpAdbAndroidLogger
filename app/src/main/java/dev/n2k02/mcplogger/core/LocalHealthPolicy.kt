package dev.n2k02.mcplogger.core

/** Bounded numeric policy shared with Rust. -1 means unavailable, never zero.
 * Inputs: elapsed ms, battery drop basis points, CPU busy/total ticks, awake ms,
 * available RAM start/end percent, max UID aggregate partial lock ms,
 * Android screen-off/on-battery elapsed ms. */
internal object LocalHealthPolicy {
    enum class Kind(val bit:Int,val signature:String) {
        BATTERY(1,"device_battery_drain"),CPU(2,"device_cpu_activity"),
        MEMORY(4,"device_memory_pressure"),WAKELOCK(8,"device_partial_wakelock")
    }
    const val INTERVAL=15*60_000L
    const val MAX_WINDOW=45*60_000L
    private const val COOLDOWN=6*60*60_000L

    fun continuousIdle(startIdle:Boolean,endIdle:Boolean,startGeneration:Long,endGeneration:Long,currentGeneration:Long)=
        startIdle&&endIdle&&startGeneration==endGeneration&&endGeneration==currentGeneration

    fun cooldownAllowed(previous:Long,now:Long)=now>0&&previous>=0&&
        (previous==0L||now>=previous&&now-previous>=COOLDOWN)

    fun managed(v:LongArray):Int {
        if(v.size!=10)return 0
        val ms=v[0]
        if(ms !in INTERVAL..MAX_WINDOW)return 0
        var flags=0
        if(v[1] in 300..10_000 && v[1]*3_600_000>=800*ms)flags=flags or 1
        if(v[3] in 1..1_000_000_000_000L && v[2] in 0..v[3] &&
            v[4] in 0..ms && v[4]*4>=ms && v[2]*100>=v[3]*60)flags=flags or 2
        if(v[5] in 0..8 && v[6] in 0..8)flags=flags or 4
        if(v[8] in 1..ms && v[9] in v[8]..ms && v[8]*10>=ms*9 &&
            v[7] in 0..v[8] && v[7]*2>=v[8])flags=flags or 8
        return flags
    }
    fun flags(v:LongArray):Int {
        val managed=managed(v)
        // Native mismatch must never produce an extra report.
        val native=NativeLogRows.healthFlags(v)
        return if(native==null)managed else native and managed
    }

    data class Cpu(val total:Long,val idle:Long)
    fun parseCpu(raw:String):Cpu? {
        if(raw.length>1024)return null
        val p=raw.trim().split(Regex("\\s+"))
        if(p.firstOrNull()!="cpu"||p.size<9)return null
        val n=p.drop(1).take(8).map{it.toLongOrNull()?:return null}
        if(n.any{it !in 0..1_000_000_000_000L})return null
        return Cpu(n.sum(),n[3]+n[4])
    }

    fun cpuDelta(before:Cpu?,after:Cpu?):Pair<Long,Long>? {
        if(before==null||after==null||after.total<=before.total||after.idle<before.idle)return null
        val total=after.total-before.total
        val idle=after.idle-before.idle
        return if(idle in 0..total) (total-idle) to total else null
    }

    data class Wake(val partial:Map<Int,Long>,val off:Long,val battery:Long,val epoch:Long)
    fun parseWake(raw:String):Wake? {
        // Same strict parser bounds and fallback; no new reads or timers.
        val native=BatteryAggregate.parse(raw,true)
        if(native!=null&&native.battery!=null&&native.epoch!=null&&native.off!=null)
            return Wake(native.partial,native.off,native.battery,native.epoch)
        return parseWakeManaged(raw)
    }
    internal fun parseWakeManaged(raw:String):Wake? {
        // Only aggregate awl and bt records; never retain per-tag or package data.
        if(raw.isBlank()||raw.length>=65_537||!raw.endsWith("\n"))return null
        val partial=mutableMapOf<Int,Long>()
        var off:Long?=null;var battery:Long?=null;var epoch:Long?=null
        for(line in raw.lineSequence().filter{it.isNotBlank()}){
            val p=line.trim().split(',',limit=32)
            if(p.size<5||p[0].toIntOrNull()==null||p[3] !in setOf("awl","bt"))return null
            if(p[2]!="l")continue
            val uid=p[1].toIntOrNull()?:return null
            when(p[3]){
                "awl"->{
                    if(uid<=0||p.size<6||partial.size>=512||uid in partial)return null
                    val ms=p[4].toLongOrNull()?.takeIf{it in 0..1_000_000_000_000L}?:return null
                    partial[uid]=ms
                }
                "bt"->{
                    if(uid!=0||p.size<12||epoch!=null)return null
                    val batteryLimit=p[5].toLongOrNull()?.takeIf{it in 0..1_000_000_000_000L}?:return null
                    battery=batteryLimit
                    epoch=p[9].toLongOrNull()?.takeIf{it>0}?:return null
                    off=p[10].toLongOrNull()?.takeIf{it in 0..batteryLimit}?:return null
                }
                else->return null
            }
        }
        return Wake(partial.takeIf{it.isNotEmpty()}?:return null,off?:return null,
            battery?:return null,epoch?:return null)
    }
    fun wakeDelta(a:Wake?,b:Wake?,elapsed:Long):LongArray? {
        if(a==null||b==null||elapsed !in INTERVAL..MAX_WINDOW||a.epoch!=b.epoch||
            b.off<a.off||b.battery<a.battery)return null
        val off=b.off-a.off;val battery=b.battery-a.battery
        if(off !in 1..elapsed||battery !in off..elapsed||
            a.partial.any{(uid,old)->(b.partial[uid]?:-1)<old})return null
        // Require both endpoints for an individual UID counter.
        val max=a.partial.maxOfOrNull{(uid,old)->(b.partial[uid]?:old)-old}?:return null
        return longArrayOf(max,off,battery)
    }
}
