import java.security.MessageDigest

import java.io.File
import org.gradle.api.tasks.testing.Test

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
val appVersion = (findProperty("appVersion") as String?) ?: "1.0"
require(Regex("""\d+\.\d""").matches(appVersion))
val versionNumber = (findProperty("appVersionCode") as String?)?.toIntOrNull()
    ?: appVersion.split(".").let { it[0].toInt() * 10 + it[1].toInt() }
val rustJniDir = layout.buildDirectory.dir("generated/rustLogJniLibs")
android {
    // Only the exact, external automatic-updater notification lint finding.
    // This host remains manual-only; its manifest intentionally removes POST_NOTIFICATIONS.
    lint { baseline = file("lint-baseline.xml") }
    ndkVersion = "28.2.13676358"
    // AGP 9.5 sourceSets requires a concrete directory; merge tasks depend
    // explicitly on the native generator below.
    sourceSets.getByName("main").jniLibs.srcDir(rustJniDir.get().asFile)
    namespace = "dev.n2k02.mcplogger"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "dev.n2k02.mcplogger"
        minSdk = 26
        targetSdk = 35
        versionCode = versionNumber
        versionName = appVersion + ((findProperty("appVersionSuffix") as String?) ?: "")
    }
    buildFeatures { compose = true; buildConfig = true }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/libcloudflared.so"
            keepDebugSymbols += "**/libtraceprocessor.so"
            keepDebugSymbols += "**/libadb_frame_scan.so"
            keepDebugSymbols += "**/libn2k02_updater_metadata.so"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildTypes {
        getByName("debug") { versionNameSuffix = "-debug" }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
}
// Updater and ADB may declare older compatible transitive theme versions.
configurations.configureEach {
    resolutionStrategy.force("dev.n2k02:theme:0.1.0-exp-bbf520932885")
    resolutionStrategy.force("dev.n2k02:updater:0.1.0-exp-11a68d0c2f74")
}
dependencies {
    implementation("dev.n2k02:theme:0.1.0-exp-bbf520932885") { version { strictly("0.1.0-exp-bbf520932885") } }
    implementation("dev.n2k02:updater:0.1.0-exp-11a68d0c2f74") { version { strictly("0.1.0-exp-11a68d0c2f74") } }
    implementation("dev.n2k02:networkcore:0.1.0-exp-0da0bf8b156e")
    implementation("dev.n2k02:adb-core:0.1.0-exp-9caa17b8470c")
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("androidx.compose.material3:material3:1.6.0-alpha03")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.bouncycastle:bcprov-jdk15to18:1.87")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.87")
    implementation("org.conscrypt:conscrypt-android:2.10.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
}
val verifySharedLibraries = tasks.register("verifySharedLibraries") {
    doLast {
        val found = configurations.getByName("implementation").dependencies
            .filter { it.group == "dev.n2k02" }
            .associate { it.name to it.version }
        val approved = mapOf("theme" to "0.1.0-exp-bbf520932885", "updater" to "0.1.0-exp-11a68d0c2f74", "adb-core" to "0.1.0-exp-9caa17b8470c", "networkcore" to "0.1.0-exp-0da0bf8b156e")
        check(found == approved) {
            "Shared N2K02 libraries must be pinned to approved versions: $approved (found $found)"
        }
        for (classpath in listOf("debugCompileClasspath", "debugRuntimeClasspath",
                "releaseCompileClasspath", "releaseRuntimeClasspath")) {
            val selected = configurations.getByName(classpath).incoming.resolutionResult
                .allComponents.mapNotNull { it.moduleVersion }
                .filter { it.group == "dev.n2k02" && it.name in approved.keys }
                .associate { it.name to it.version }
            check(selected == approved) {
                "$classpath resolved $selected; expected approved shared libraries $approved"
            }
            logger.lifecycle("$classpath verified shared libraries: $selected")
        }
    }
}
// The shared theme calls Material3 expressive APIs whose ABI can change between alphas.
// Inspect resolved artifacts, not just the version declared in dependencies.
val verifyComposeMaterial3RuntimeAbi = tasks.register("verifyComposeMaterial3RuntimeAbi") {
    doLast {
        val expected = "1.6.0-alpha03"
        for (classpath in listOf("debugCompileClasspath", "debugRuntimeClasspath",
                "releaseCompileClasspath", "releaseRuntimeClasspath")) {
            val material3 = configurations.getByName(classpath).incoming.resolutionResult
                .allComponents.mapNotNull { it.moduleVersion }
                .filter { it.group == "androidx.compose.material3" &&
                    it.name in setOf("material3", "material3-android") }
            check(material3.isNotEmpty() && material3.all { it.version == expected }) {
                "$classpath resolved $material3; expected Material3 $expected for shared-theme ABI"
            }
        }
    }
}
// Keep Cargo output isolated in this app's Gradle build directory. The native
// component is required in CI packaging; unsupported runtime ABIs still use Kotlin.
val rustSources = rootProject.fileTree("native/log-parser") { exclude("target/**") }
val rustScript = rootProject.file(".github/scripts/build-log-parser.sh")
val rustNdkDirectory = androidComponents.sdkComponents.ndkDirectory
val buildRustLogParser = tasks.register<Exec>("buildRustLogParser") {
    inputs.files(rustSources, rustScript)
    inputs.property("rustToolchain", "1.101.0")
    inputs.property("ndkVersion", "28.2.13676358")
    outputs.dir(rustJniDir)
    doFirst {
        commandLine("bash", rustScript.absolutePath, "android",
            rustJniDir.get().asFile.absolutePath,
            layout.buildDirectory.dir("rustLogCargo").get().asFile.absolutePath,
            rustNdkDirectory.get().asFile.absolutePath)
    }
}
tasks.matching { it.name == "preBuild" || it.name.endsWith("JniLibFolders") ||
        it.name.endsWith("NativeLibs") }.configureEach { dependsOn(buildRustLogParser) }

// Verified host JNI build in CI. Local JVM-only tests still exercise Kotlin
// fallback and offset validation if the optional host JNI library is absent.
if (providers.environmentVariable("N2K02_VERIFY_RUST_HOST").orNull == "1") {
    tasks.withType<Test>().configureEach {
        val hostNativePath = rootProject.layout.buildDirectory.dir("rust-log-host").get().asFile.absolutePath
        systemProperty("java.library.path", hostNativePath + File.pathSeparator + System.getProperty("java.library.path"))
        testLogging { showStandardStreams = true }
    }
}
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifySharedLibraries, verifyComposeMaterial3RuntimeAbi)
}

// Set these only from the exact independently verified shared ARNE package.
val networkCoreVersion = "0.1.0-exp-0da0bf8b156e"
val networkCoreChecksum = "274d5549e4918b3be87618b368bcd51a68c9b189e5e4a87ead7b5eaf1c52bcb7"
val verifyNetworkCoreArtifact = tasks.register("verifyNetworkCoreArtifact") {
    group = "verification"
    doLast {
        val dep = dependencies.create("dev.n2k02:networkcore:$networkCoreVersion@aar")
        val original = configurations.detachedConfiguration(dep).apply { isTransitive = false }.singleFile
        val digest = MessageDigest.getInstance("SHA-256")
        original.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) { val n = input.read(buf); if (n < 0) break; digest.update(buf, 0, n) }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        check(sha == networkCoreChecksum) { "ARNE AAR checksum mismatch" }
        for (name in listOf("debugCompileClasspath", "debugRuntimeClasspath", "releaseCompileClasspath", "releaseRuntimeClasspath")) {
            val versions = configurations.getByName(name).incoming.resolutionResult.allComponents
                .mapNotNull { it.moduleVersion }.filter { it.group == "dev.n2k02" && it.name == "networkcore" }
                .map { it.version }.distinct()
            check(versions == listOf(networkCoreVersion)) { "$name must resolve the verified ARNE version: $versions" }
        }
    }
}
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach { dependsOn(verifyNetworkCoreArtifact) }

val verifyAdbCoreArtifact = tasks.register("verifyAdbCoreArtifact") {
    group = "verification"
    doLast {
        val dep = dependencies.create("dev.n2k02:adb-core:0.1.0-exp-9caa17b8470c@aar")
        val original = configurations.detachedConfiguration(dep).apply { isTransitive = false }.singleFile
        val digest = MessageDigest.getInstance("SHA-256")
        original.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) { val n = input.read(buf); if (n < 0) break; digest.update(buf, 0, n) }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        check(sha == "278275a8e5525a84398c7fbde8a5e169d9b14776c8625bd67725bb6d37c137c1") { "ADB Core AAR checksum mismatch" }
        logger.lifecycle("Verified exact ADB Core AAR digest $sha")
    }
}
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach { dependsOn(verifyAdbCoreArtifact) }

// Verified exact immutable Maven artifact; no dynamic or general experimental version exception.
val verifiedUpdaterVersion = "0.1.0-exp-11a68d0c2f74"
val verifiedUpdaterChecksum = "163ef0ec28efa79f458cea2901d2da613fb25ce2d61aad7d2fc956963621f698"
val verifyUpdaterArtifact = tasks.register("verifyUpdaterArtifact") {
    group = "verification"
    doLast {
        val dep = dependencies.create("dev.n2k02:updater:$verifiedUpdaterVersion@aar")
        val original = configurations.detachedConfiguration(dep).apply { isTransitive = false }.singleFile
        val digest = MessageDigest.getInstance("SHA-256")
        original.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) { val n = input.read(buf); if (n < 0) break; digest.update(buf, 0, n) }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        check(sha == verifiedUpdaterChecksum) { "Updater AAR checksum mismatch" }
        for (name in listOf("debugCompileClasspath", "debugRuntimeClasspath", "releaseCompileClasspath", "releaseRuntimeClasspath")) {
            val result = configurations.getByName(name).incoming.resolutionResult
            val components = result.allComponents.mapNotNull { it.moduleVersion }
            val up = components.filter { it.group == "dev.n2k02" && it.name == "updater" }.map { it.version }.distinct()
            val core = components.filter { it.group == "dev.n2k02" && it.name == "networkcore" }.map { it.version }.distinct()
            check(up == listOf(verifiedUpdaterVersion)) { "$name must resolve exact verified updater: $up" }
            check(core == listOf(networkCoreVersion)) { "$name must resolve exact verified NetworkCore: $core" }
            // Updater declares implementation(networkcore), so its edge is exposed at runtime.
            if (name.endsWith("RuntimeClasspath")) {
                val edges = result.allDependencies.filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()
                    .filter { edge ->
                        val from = edge.from.moduleVersion
                        val requested = edge.requested as? org.gradle.api.artifacts.component.ModuleComponentSelector
                        from?.let { it.group == "dev.n2k02" && it.name == "updater" } == true &&
                            requested != null && requested.group == "dev.n2k02" && requested.module == "networkcore"
                    }
                check(edges.isNotEmpty() && edges.all { edge ->
                    val requested = edge.requested as org.gradle.api.artifacts.component.ModuleComponentSelector
                    requested.version == networkCoreVersion && edge.selected.moduleVersion?.version == networkCoreVersion
                }) { "$name must resolve updater's exact declared NetworkCore edge" }
                logger.lifecycle("$name verified updater's declared NetworkCore edge $networkCoreVersion")
            }
            logger.lifecycle("$name verified updater $verifiedUpdaterVersion and NetworkCore $networkCoreVersion")
        }
    }
}
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifyUpdaterArtifact, verifyNetworkCoreArtifact)
}

verifySharedLibraries.configure { dependsOn(verifyUpdaterArtifact, verifyNetworkCoreArtifact) }

// Immutable neutral dashboard theme; validate the actual original AAR as well
// as the resolved graph verified above, before every Android build.
val verifyDashboardThemeArtifact = tasks.register("verifyDashboardThemeArtifact") {
    group = "verification"
    doLast {
        val dep = dependencies.create("dev.n2k02:theme:0.1.0-exp-bbf520932885@aar")
        val original = configurations.detachedConfiguration(dep).apply { isTransitive = false }.singleFile
        val digest = MessageDigest.getInstance("SHA-256")
        original.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) { val n = input.read(buf); if (n < 0) break; digest.update(buf, 0, n) }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        check(sha == "dcb9757972cdc9c35683446157456371b9269a3ceb307e1c4f830e2b3878b812") { "Theme AAR checksum mismatch" }
        logger.lifecycle("Verified exact neutral Theme AAR digest $sha")
    }
}
verifySharedLibraries.configure { dependsOn(verifyDashboardThemeArtifact) }
