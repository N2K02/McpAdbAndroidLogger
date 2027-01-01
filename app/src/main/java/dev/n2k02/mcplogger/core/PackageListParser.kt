package dev.n2k02.mcplogger.core

/**
 * Parses "pm list packages -3 -U" output produced by the authorized shell.
 * Using shell-reported UIDs avoids requesting Android QUERY_ALL_PACKAGES access.
 */
object PackageListParser {
    private val row = Regex("""^package:([A-Za-z0-9_][A-Za-z0-9_.]*)\s+uid:(\d+)\s*$""")
    internal const val INVENTORY_COMMAND="pm list packages -3 -U; echo __MCP_ALL_PACKAGES__; pm list packages -U"
    internal fun inventory(output:String):Pair<Map<String,String>,Map<String,String>> {
        val sections=output.split("__MCP_ALL_PACKAGES__",limit=2)
        val thirdParty=parse(sections[0])
        val all=sections.getOrNull(1)?.let(::parse).orEmpty()
        return thirdParty to (all+thirdParty)
    }
    fun parse(output: String): Map<String, String> =
        output.lineSequence().mapNotNull { raw ->
            val match = row.matchEntire(raw.trim()) ?: return@mapNotNull null
            match.groupValues[1] to match.groupValues[2]
        }.toMap()
}
