package dev.n2k02.mcplogger.core

/**
 * A batch of already sorted, bounded incident rows. All UID normalization,
 * exact PID keys, tag classification and subsequent redaction stay in Kotlin.
 * Native sees only ephemeral integer equality keys, epoch milliseconds and
 * marker flags; neither raw logs, names nor identity strings cross this JNI.
 */
internal class IncidentContextPlan private constructor(
    private val rows: List<LogEvent>,
    private val keys: IntArray,
    private val plan: IntArray,
) {
    companion object {
        private const val MAX_ROWS=2000
        private const val MAX_WINDOW_ROWS=192
        private const val MAX_WINDOW_MS=2000L
        private val pidPattern=Regex("[0-9]{1,9}")

        internal fun build(rows: List<LogEvent>, markers: Array<String?>,
            execute: (IntArray, LongArray) -> IntArray? = NativeLogRows::incidentContext): IncidentContextPlan? {
            if(rows.size !in 1..MAX_ROWS || markers.size!=rows.size)return null
            val keys=IntArray(rows.size*2)
            val times=LongArray(rows.size)
            // Cache exact canonical aliases once per raw UID. No hash-derived
            // identity is used; nested maps resolve collisions by String equality.
            val identities=HashMap<String,String?>()
            val byIdentity=HashMap<String,MutableMap<String,Int>>()
            // PID validation once per distinct raw PID, preserving leading zeros.
            val validPids=HashMap<String,Boolean>()
            var nextKey=0
            for(i in rows.indices){
                val row=rows[i]
                times[i]=row.epochMillis
                if(!identities.containsKey(row.uid))identities[row.uid]=IncidentEvidence.uidIdentity(row.uid)
                val identity=identities[row.uid]?:continue
                if(!validPids.getOrPut(row.pid){pidPattern.matches(row.pid)})continue
                val id=byIdentity.getOrPut(identity){HashMap()}
                keys[2*i]=id.getOrPut(row.pid){++nextKey}
                keys[2*i+1]=(if(markers[i]!=null)1 else 0) or
                    (if(row.tag=="AndroidRuntime"&&row.message.startsWith("FATAL EXCEPTION"))2 else 0)
            }
            val result=execute(keys,times)?:return null
            if(!validate(keys,result,markers))return null
            return IncidentContextPlan(rows,keys,result)
        }

        /** Validate the nearest same-key edges in one linear primitive pass:
         * a malformed result cannot jump past another fatal or attribute
         * a different process. No regex/string work is repeated in validation. */
        internal fun validate(keys: IntArray, result: IntArray, markers: Array<String?>):Boolean {
            if(keys.size%2!=0||result.size!=keys.size||markers.size!=keys.size/2||markers.size>MAX_ROWS)return false
            val n=markers.size
            val previous=IntArray(n+1){-1}
            for(i in 0 until n){
                val key=keys[2*i]
                val flag=keys[2*i+1]
                val next=result[2*i]
                val count=result[2*i+1]
                if(key !in 0..n||flag !in 0..3||(next!=-1&&next !in i+1 until n))return false
                if(key==0){
                    if(next!=-1||count!=-1||flag!=0)return false
                    continue
                }
                if(flag and 1!=0){
                    if(markers[i]==null||count !in 0 until MAX_WINDOW_ROWS)return false
                }else if(count!=-1)return false
                val prior=previous[key]
                if(prior!=-1&&result[2*prior]!=i)return false
                previous[key]=i
            }
            return previous.all{it==-1||result[2*it]==-1}
        }
    }

    /** Null requests the original complete managed scan for this marker. */
    internal fun context(i:Int):List<LogEvent>? {
        if(i !in rows.indices||keys[2*i]==0||plan[2*i+1]<0)return null
        val count=plan[2*i+1]
        val result=ArrayList<LogEvent>(count)
        var cursor=plan[2*i]
        val start=rows[i].epochMillis
        fun allowed(j:Int)=j in i+1 until minOf(i+MAX_WINDOW_ROWS,rows.size)&&
            keys[2*j]==keys[2*i]&&rows[j].epochMillis>=start&&
            rows[j].epochMillis-start<=MAX_WINDOW_MS&&keys[2*j+1] and 2==0
        repeat(count){
            if(!allowed(cursor))return null
            result+=rows[cursor]
            cursor=plan[2*cursor]
        }
        // If native undercounts the eligible sequence, refuse partial evidence.
        if(allowed(cursor))return null
        return result
    }
}
