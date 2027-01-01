package dev.n2k02.mcplogger.core

import org.json.JSONObject

internal enum class ReleaseChannel(val label: String) { EXPERIMENTAL("Experimental"), STABLE("Stable"), DISABLED("Disabled") }
internal data class DeploymentTarget(val repository: String, val packageName: String, val channel: ReleaseChannel = ReleaseChannel.EXPERIMENTAL)
internal data class DeploymentRelease(val tag: String, val version: Long, val url: String, val size: Long, val sha: String, val run: Long, val commit: String, val notes: String, val name: String, val channel: ReleaseChannel = ReleaseChannel.EXPERIMENTAL)

/** Only locally approved N2K02 repositories and existing non-control-plane apps. */
internal object DeploymentPolicy {
    const val MAX_BYTES = 512L * 1024 * 1024
    private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    private val blocked = setOf("dev.n2k02.mcplogger","dev.n2k02.localadb","dev.n2k02.nshield","moe.shizuku.privileged.api")
    fun validPackage(value: String) = value.length in 3..180 && packagePattern.matches(value)
    fun allowedPackage(value: String) = validPackage(value) && value.lowercase() !in blocked
    fun targets(text: String): List<DeploymentTarget> {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        require(lines.size <= 20)
        val result = lines.map { line ->
            val fields = line.split("=")
            require(fields.size == 2)
            val repo = fields[0].trim().removePrefix("N2K02/")
            val pkg = fields[1].trim()
            require(repo.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,79}")) && allowedPackage(pkg))
            DeploymentTarget(repo,pkg)
        }
        require(result.map { it.packageName }.distinct().size == result.size)
        return result
    }

    fun release(target: DeploymentTarget, release: JSONObject, installed: Long): DeploymentRelease? {
        if (release.optBoolean("draft") || target.channel == ReleaseChannel.DISABLED ||
            !release.has("prerelease") || release.optBoolean("prerelease") != (target.channel == ReleaseChannel.EXPERIMENTAL)) return null
        val tag = release.optString("tag_name")
        val run = if (target.channel == ReleaseChannel.EXPERIMENTAL) {
            val match = Regex("experimental-pr-[1-9][0-9]*-run-([1-9][0-9]*)").matchEntire(tag) ?: return null
            match.groupValues[1].toLongOrNull() ?: return null
        } else {
            if (!Regex("v[0-9]+(?:\\.[0-9]+){1,3}").matches(tag)) return null
            0L // Stable tags identify commits, not CI run numbers.
        }
        val body = release.optString("body")
        val version = Regex("(?m)^Version code: ([0-9]+)\\s*$").find(body)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        if (version <= installed) return null
        val commit = Regex("Built from `([a-fA-F0-9]{7,40})`").find(body)?.groupValues?.get(1)?.lowercase() ?: return null
        val assets = release.optJSONArray("assets") ?: return null
        val apks = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }.filter { it.optString("name").endsWith(".apk") }
        val asset = apks.singleOrNull() ?: return null
        val name = asset.optString("name")
        if (!name.matches(Regex("[A-Za-z0-9_.-]+\\.apk")) || asset.optString("state") != "uploaded") return null
        val size = asset.optLong("size")
        val sha = asset.optString("digest").removePrefix("sha256:")
        val url = "https://github.com/N2K02/${target.repository}/releases/download/$tag/$name"
        if (size !in 1..MAX_BYTES || !sha.matches(Regex("[a-f0-9]{64}")) ||
            asset.optString("digest") != "sha256:$sha" || asset.optString("browser_download_url") != url) return null
        return DeploymentRelease(tag,version,url,size,sha,run,commit,body.take(8000),name,target.channel)
    }
    fun green(release: DeploymentRelease, run: JSONObject, tagCommit: String, built: JSONObject): Boolean {
        val actual = built.optString("sha")
        val parents = built.optJSONArray("parents")
        val linked = actual == tagCommit || (parents != null && (0 until parents.length()).any { parents.optJSONObject(it)?.optString("sha") == tagCommit })
        val common = run.optString("status") == "completed" && run.optString("conclusion") == "success" &&
            tagCommit.matches(Regex("[a-f0-9]{40}")) && run.optString("head_sha") == tagCommit &&
            actual.matches(Regex("[a-f0-9]{40}")) && actual.startsWith(release.commit)
        if (!common) return false
        return when (release.channel) {
            ReleaseChannel.EXPERIMENTAL -> run.optString("event") == "pull_request" && run.optLong("run_number") == release.run &&
                run.optString("name") in setOf("Build APK","MCP experimental APK verification") && linked
            ReleaseChannel.STABLE -> actual == tagCommit && run.optString("name") == "Build APK" &&
                run.optString("head_branch") == "main" && run.optString("event") == "push" && run.optLong("run_number") > 0
            ReleaseChannel.DISABLED -> false
        }
    }
}
