package dev.n2k02.mcplogger.core

/** Extract only safe module basenames and relative offsets from a correlated
 * debuggerd record. Never persist paths, abort messages or memory/register dumps. */
internal object NativeIncidentEvidence {
    private val header=Regex("""^\s*pid:\s*(\d{1,9}),\s*tid:\s*\d{1,9},.*>>>\s*([A-Za-z][A-Za-z0-9_.:-]{1,119})\s*<<<\s*$""")
    private val uid=Regex("""^\s*uid:\s*(\d{1,9})\s*$""")
    private val stack=Regex("""^\s*#\d{1,3}\s+pc\s+([0-9a-fA-F]{4,16})\s+(\S+).*""")
    private val module=Regex("""[A-Za-z0-9_.+-]{1,80}\.so""")
    data class Result(val process:String?,val frames:List<String>,val rows:Int)
    fun extract(rows:List<LogEvent>,event:LogEvent,identity:String):Result? {
        if(!identity.matches(Regex("[0-9]{1,9}")))return null
        val groups=rows.asSequence().filter{it.epochMillis in event.epochMillis..event.epochMillis+10_000 &&
            it.tag=="DEBUG" && IncidentEvidence.uidIdentity(it.uid) in setOf("0","1000")}
            .groupBy{it.pid}
        val matches=groups.values.mapNotNull{group->
            val headers=group.mapNotNull{header.matchEntire(it.message.take(300))}
            if(headers.size!=1||headers.single().groupValues[1]!=event.pid)return@mapNotNull null
            val identities=group.mapNotNull{uid.matchEntire(it.message.take(40))?.groupValues?.get(1)}.distinct()
            if(identities.singleOrNull()!=identity)return@mapNotNull null
            val frames=group.mapNotNull{row->
                val m=stack.matchEntire(row.message.take(500))?:return@mapNotNull null
                val name=m.groupValues[2].substringAfterLast('/')
                if(!module.matches(name)||SensitiveLogRedactor.redact(name)!=name)null
                else name+"@"+m.groupValues[1].lowercase()
            }.distinct().take(12)
            Result(headers.single().groupValues[2],frames,group.size)
        }
        return matches.singleOrNull()
    }
}
