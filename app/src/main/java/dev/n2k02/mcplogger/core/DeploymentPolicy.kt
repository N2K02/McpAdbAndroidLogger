package dev.n2k02.mcplogger.core

import org.json.JSONObject

internal enum class ReleaseChannel(val label: String) { EXPERIMENTAL("Experimental"), STABLE("Stable"), BETA("Beta"), ALPHA("Alpha"), DISABLED("Disabled") }
internal data class DeploymentTarget(val repository: String, val packageName: String, val channel: ReleaseChannel = ReleaseChannel.EXPERIMENTAL)
internal data class DeploymentRelease(val tag: String, val version: Long, val url: String, val size: Long, val sha: String, val run: Long, val commit: String, val notes: String, val name: String, val channel: ReleaseChannel = ReleaseChannel.EXPERIMENTAL)

/** Exact GitHub release URLs and existing non-control-plane packages. */
internal object DeploymentPolicy {
    const val MAX_BYTES = 512L * 1024 * 1024
    private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    // Both standard and explicitly supported Gecko PR releases use the exact PR build contract.
    private val experimentalPrTag = Regex("experimental(?:-gecko)?-pr-[1-9][0-9]*-run-([1-9][0-9]*)")
    private val blocked = setOf("dev.n2k02.mcplogger","dev.n2k02.localadb","dev.n2k02.nshield","moe.shizuku.privileged.api")
    fun validPackage(value: String) = value.length in 3..180 && packagePattern.matches(value)
    fun allowedPackage(value: String) = validPackage(value) && value.lowercase() !in blocked
    const val MAX_APPROVED = 100
    fun repository(value: String): String? {
        val raw = value.trim().removePrefix("https://github.com/").trimEnd('/')
        val parts = if ('/' in raw) raw.split('/') else listOf("N2K02", raw)
        if (parts.size != 2 || !parts[0].matches(Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}")) ||
            !parts[1].matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,79}")) || parts[1].endsWith(".git",true)) return null
        return if (parts[0].equals("N2K02",true)) parts[1] else parts.joinToString("/")
    }
    fun fullRepository(value: String) = if ('/' in value) value else "N2K02/$value"
    fun approvedTargets(old: List<DeploymentTarget>, target: DeploymentTarget, approved: Boolean): List<DeploymentTarget> {
        require(allowedPackage(target.packageName) && repository(target.repository) == target.repository)
        val remaining = old.filterNot { it.packageName == target.packageName }
        return (if (approved) remaining + target else remaining).also { require(it.size <= MAX_APPROVED) }
    }
    fun channelOf(tag: String, prerelease: Boolean): ReleaseChannel? {
        if (!tag.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,119}"))) return null
        val kind = when {
            experimentalPrTag.matches(tag) -> ReleaseChannel.EXPERIMENTAL
            Regex("(?i)(?:^|[._-])alpha(?:[0-9._-]|$)").containsMatchIn(tag) -> ReleaseChannel.ALPHA
            Regex("(?i)(?:^|[._-])beta(?:[0-9._-]|$)").containsMatchIn(tag) -> ReleaseChannel.BETA
            Regex("(?i)(?:^|[._-])experimental(?:[0-9._-]|$)").containsMatchIn(tag) -> ReleaseChannel.EXPERIMENTAL
            Regex("v?[0-9]+(?:\\.[0-9]+){1,3}").matches(tag) -> ReleaseChannel.STABLE
            else -> return null
        }
        return kind.takeIf { prerelease == (it != ReleaseChannel.STABLE) }
    }
    data class DirectRelease(val repository: String, val tag: String, val channel: ReleaseChannel)
    fun directRelease(url: String): DirectRelease? {
        if (url.length > 1000) return null
        val match = Regex("https://github\\.com/([A-Za-z0-9][A-Za-z0-9-]{0,38})/([A-Za-z0-9][A-Za-z0-9_.-]{0,79})/releases/download/([A-Za-z0-9][A-Za-z0-9._-]{0,119})/([A-Za-z0-9_.-]+\\.apk)").matchEntire(url) ?: return null
        val (owner, repo, tag) = match.destructured
        val canonical = repository("$owner/$repo") ?: return null
        if (fullRepository(canonical) != "$owner/$repo") return null
        val channel = channelOf(tag,false) ?: channelOf(tag,true) ?: return null
        return DirectRelease(canonical,tag,channel)
    }
    fun urlTag(target: DeploymentTarget, url: String): String? {
        val prefix = "https://github.com/" + fullRepository(target.repository) + "/releases/download/"
        if (!url.startsWith(prefix) || url.length > 1000) return null
        val parts = url.removePrefix(prefix).split('/')
        if (parts.size != 2 || !parts[1].matches(Regex("[A-Za-z0-9_.-]+\\.apk"))) return null
        return parts[0].takeIf { channelOf(it, target.channel != ReleaseChannel.STABLE) == target.channel }
    }
    fun targets(text: String): List<DeploymentTarget> {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        require(lines.size <= MAX_APPROVED)
        val result = lines.map { line ->
            val fields = line.split("=")
            require(fields.size == 2)
            val repo = requireNotNull(repository(fields[0]))
            val pkg = fields[1].trim()
            require(allowedPackage(pkg))
            DeploymentTarget(repo,pkg)
        }
        require(result.map { it.packageName }.distinct().size == result.size)
        return result
    }

    fun release(target: DeploymentTarget, release: JSONObject, installed: Long, exactUrl: String? = null): DeploymentRelease? {
        if (release.optBoolean("draft") || !release.has("prerelease") || target.channel == ReleaseChannel.DISABLED) return null
        val tag = release.optString("tag_name")
        if (channelOf(tag, release.optBoolean("prerelease")) != target.channel) return null
        val run = experimentalPrTag.matchEntire(tag)?.let { it.groupValues[1].toLongOrNull() ?: return null } ?: 0L
        val body = release.optString("body")
        val version = Regex("(?m)^Version code: ([0-9]+)\\s*$").find(body)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        if (version <= installed) return null
        val commit = Regex("Built from `([a-fA-F0-9]{7,40})`").find(body)?.groupValues?.get(1)?.lowercase() ?: return null
        val assets = release.optJSONArray("assets") ?: return null
        val apks = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }.filter { it.optString("name").endsWith(".apk") }
        val asset = (if (exactUrl == null) apks.singleOrNull() else apks.singleOrNull { it.optString("browser_download_url") == exactUrl }) ?: return null
        val name = asset.optString("name")
        if (!name.matches(Regex("[A-Za-z0-9_.-]+\\.apk")) || asset.optString("state") != "uploaded") return null
        val size = asset.optLong("size")
        val sha = asset.optString("digest").removePrefix("sha256:")
        val url = "https://github.com/${fullRepository(target.repository)}/releases/download/$tag/$name"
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
        if (run.optString("name") !in setOf("Build APK","MCP experimental APK verification") || run.optLong("run_number") <= 0 || release.channel == ReleaseChannel.DISABLED) return false
        if (release.channel == ReleaseChannel.EXPERIMENTAL && release.run > 0)
            return run.optString("event") == "pull_request" && run.optLong("run_number") == release.run && linked
        if (actual != tagCommit || run.optString("name") != "Build APK") return false
        val event = run.optString("event")
        val branch = run.optString("head_branch")
        return if (release.channel == ReleaseChannel.STABLE)
            event == "push" && branch in setOf("main", "master", release.tag)
        else (event == "push" && branch in setOf("main", "master", release.tag)) || (event == "release" && branch == release.tag)
    }
}
