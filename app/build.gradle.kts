plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
val appVersion = (findProperty("appVersion") as String?) ?: "1.0"
require(Regex("""\d+\.\d""").matches(appVersion))
val versionNumber = (findProperty("appVersionCode") as String?)?.toIntOrNull()
    ?: appVersion.split(".").let { it[0].toInt() * 10 + it[1].toInt() }
android {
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
dependencies {
    implementation("dev.n2k02:theme:0.1.21")
    implementation("dev.n2k02:updater:0.1.52")
    implementation("dev.n2k02:adb-core:0.1.11")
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
        val approved = mapOf("theme" to "0.1.21", "updater" to "0.1.52", "adb-core" to "0.1.11")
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
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifySharedLibraries, verifyComposeMaterial3RuntimeAbi)
}
