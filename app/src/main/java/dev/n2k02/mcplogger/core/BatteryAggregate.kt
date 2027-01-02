package dev.n2k02.mcplogger.core

/** Numeric aggregate-only batterystats rows. The on-demand caller never
 * forwards package, tag-level wakelock or other records to this native parser.
 * Invalid/noncanonical native input or output requests the complete managed path. */
internal object BatteryAggregate {
    const val MAX_UNITS=524_288
    data class Counters(val partial:Map<Int,Long>,val battery:Long?,val epoch:Long?,val off:Long?)

    /** Fourth exact CSV field, without splitting or allocating all columns. */
    internal fun isAggregate(row:String):Boolean {
        var start=0
        repeat(3){
            val comma=row.indexOf(',',start)
            if(comma<0)return false
            start=comma+1
        }
        return (row.startsWith("awl,",start)||row.startsWith("bt,",start))
    }

    internal fun parse(raw:String,strict:Boolean,
        execute:(String,Boolean)->LongArray?=NativeLogRows::batteryAggregate):Counters? {
        if(raw.length>MAX_UNITS||(strict&&raw.length>65_536))return null
        // The automatic shell read is filtered; reject any unexpected record
        // type before the JNI boundary, even if grep matched in another field.
        if(strict&&raw.lineSequence().any{it.isNotBlank()&&!isAggregate(it.trim())})return null
        val values=execute(raw,strict)?:return null
        return decode(values,strict)
    }
    internal fun decode(values:LongArray,strict:Boolean):Counters? {
        if(values.size<3||(values.size-3)%2!=0||
            (values.size-3)/2>(if(strict)512 else 4096))return null
        if(values[0]<-1||values[1]<-1||values[1]==0L||values[2]<-1)return null
        val battery=values[0].takeIf{it>=0}
        val epoch=values[1].takeIf{it>0}
        val off=values[2].takeIf{it>=0}
        if(strict&&(battery==null||battery>1_000_000_000_000L||epoch==null||
                    off==null||off>battery||values.size==3))return null
        val partial=LinkedHashMap<Int,Long>((values.size-3)/2)
        for(i in 3 until values.size step 2){
            val uid=values[i]
            val ms=values[i+1]
            if(uid !in 1..Int.MAX_VALUE.toLong()||ms !in 0..1_000_000_000_000L||
                partial.put(uid.toInt(),ms)!=null)return null
        }
        return Counters(partial,battery,epoch,off)
    }
}
