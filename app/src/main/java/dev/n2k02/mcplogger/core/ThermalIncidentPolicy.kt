package dev.n2k02.mcplogger.core

/** Pure bounded Android status policy. Record severe+ once per episode;
 * escalation is meaningful, ordinary flapping is rate limited across restarts. */
internal object ThermalIncidentPolicy {
    data class Decision(val peak:Int,val report:Boolean)
    private const val SEVERE=3
    private const val MAX_STATUS=6
    private const val COOLDOWN=15*60_000L

    fun decide(previous:Int,current:Int,lastEvent:Long,now:Long):Decision? {
        if(previous !in 0..MAX_STATUS || current !in 0..MAX_STATUS || lastEvent<0 || now<=0)return null
        if(current<SEVERE)return if(previous==0)null else Decision(0,false)
        if(current<=previous)return null
        if(now<lastEvent)return null
        if(previous==0 && lastEvent>0 && now-lastEvent<COOLDOWN)return null
        return Decision(current,true)
    }
}
