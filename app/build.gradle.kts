import java.security.MessageDigest
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// One decimal place, starting at 1.0. CI passes the next number (-PappVersion=1.1).
val appVersion = (findProperty("appVersion") as String?) ?: "1.0"
require(Regex("""\d+\.\d""").matches(appVersion)) { "appVersion must look like 1.0, got $appVersion" }
val appVersionCode = (findProperty("appVersionCode") as String?)?.toIntOrNull()
    ?: appVersion.split(".").let { (major, minor) -> major.toInt() * 10 + minor.toInt() }
val appVersionSuffix = (findProperty("appVersionSuffix") as String?) ?: ""

android {
    namespace = "com.aidx.app"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "com.aidx.app"
        minSdk = 26
        targetSdk = 37
        versionName = appVersion + appVersionSuffix
        versionCode = appVersionCode
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    buildTypes {
        getByName("debug") { versionNameSuffix = "-debug" }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Left unsigned here: CI signs it (see .github/workflows/build.yml).
        }
    }

    // Keep source/license notices alongside distributed native binaries.
    sourceSets.getByName("main").assets.srcDir(rootProject.file("licenses"))
    buildFeatures { compose = true }
    packaging { resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*") }
    testOptions { unitTests.isIncludeAndroidResources = true }
    lint { disable += "UnsafeOptInUsageError" }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val material3Version = "1.6.0-alpha03"
val media3Version = providers.gradleProperty("media3Version").get()
val themeVersion = "0.1.0-exp-3139415ce1d1"
val themeChecksum = "426a6b5dd71dda1f6a7221676200f83f42cdf63e02c12fad1928fc01744403e5"

dependencies {
    implementation(project(":engine"))
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("dev.n2k02:updater:0.1.0-exp-c34ddeea1260") { version { strictly("0.1.0-exp-c34ddeea1260") } }
    implementation("dev.n2k02:theme:$themeVersion") { version { strictly(themeVersion) } }
    implementation("dev.n2k02:networkcore:0.1.0-exp-0da0bf8b156e")
    implementation("androidx.compose.material3:material3:$material3Version")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    listOf("ui", "session", "exoplayer-hls", "exoplayer-dash", "exoplayer-rtsp", "cast", "inspector").forEach { implementation("androidx.media3:media3-$it:$media3Version") }
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.mediarouter:mediarouter:1.9.1")
    implementation("androidx.fragment:fragment:1.9.2") // Cast brings an outdated one
    implementation("com.hierynomus:smbj:0.15.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
}

// Shared updater compatibility contract: every Android build must use a pinned
// dev.n2k02:updater version >= 0.1.54. This task is also available standalone.
val verifySharedUpdaterVersion = tasks.register("verifySharedUpdaterVersion") {
    group = "verification"
    description = "Reject missing, dynamic, or outdated shared Android updater dependencies"
    doLast {
        val updaterDependencies = configurations
            .filter { it.name == "implementation" || it.name == "api" || it.name.endsWith("Implementation") }
            .flatMap { it.dependencies }
            .filter { it.group == "dev.n2k02" && it.name == "updater" }
        check(updaterDependencies.isNotEmpty()) {
            "Missing dev.n2k02:updater dependency. Require a pinned version >= 0.1.54."
        }
        updaterDependencies.forEach { dependency ->
            val version = dependency.version ?: error("dev.n2k02:updater must have a pinned version >= 0.1.54")
            // Accept only this independently verified experiment, not arbitrary previews.
            if (version == "0.1.0-exp-c34ddeea1260") return@forEach
            val segments = version.split('.').map { it.toIntOrNull() }
            check(segments.size >= 3 && segments.all { it != null }) {
                "dev.n2k02:updater:$version is not a pinned numeric release version."
            }
            val different = segments.filterNotNull().zip(listOf(0, 1, 54))
                .firstOrNull { (actual, minimum) -> actual != minimum }
            check(different == null || different.first > different.second) {
                "dev.n2k02:updater:$version is outdated; require >= 0.1.54."
            }
        }
    }
}
// The published theme uses the Expressive Material3 ABI. Verify the selected
// resolved component, not the declared dependency (the BOM can override it).
val verifyComposeMaterial3RuntimeAbi = tasks.register("verifyComposeMaterial3RuntimeAbi") {
    group = "verification"
    description = "Verify the shared library pins and Material3 ABI in debug and release compile/runtime classpaths"
    doLast {
        val shared = configurations.getByName("implementation").dependencies
            .filter { it.group == "dev.n2k02" && it.name in listOf("theme", "updater") }
        check(shared.map { it.name }.sorted() == listOf("theme", "updater")) { "Require exactly one shared theme and updater pin" }
        listOf("debugCompileClasspath", "debugRuntimeClasspath", "releaseCompileClasspath", "releaseRuntimeClasspath").forEach { name ->
            val components = configurations.getByName(name).incoming.resolutionResult.allComponents.mapNotNull { it.moduleVersion }
            shared.forEach { dependency ->
                val selected = components.filter { it.group == dependency.group && it.name == dependency.name }.map { it.version }.distinct()
                check(selected == listOf(dependency.version)) {
                    "$name resolves ${dependency.name} to $selected; expected pinned ${dependency.version}"
                }
                logger.lifecycle("$name: ${dependency.name} resolved ${selected.single()}")
            }
            val versions = components.filter { it.group == "androidx.compose.material3" && it.name == "material3" }.map { it.version }.distinct()
            check(versions == listOf(material3Version)) {
                "$name resolves Material3 to $versions; AIDX requires $material3Version for the shared theme ABI"
            }
            val platformVersions = components.filter { it.group == "androidx.compose.material3" && it.name == "material3-android" }.map { it.version }.distinct()
            check(platformVersions.all { it == material3Version }) {
                "$name resolves Material3 Android to $platformVersions; expected $material3Version"
            }
        }
    }
}
// preBuild precedes both release and debug APK builds; check covers verification.
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    // Keep the standalone updater hook for the shared compatibility workflow.
    dependsOn(verifySharedUpdaterVersion)
    dependsOn(verifyComposeMaterial3RuntimeAbi)
}

// Resolve the original external AAR in isolation, not AGP's project-artifact variants.
val networkCoreVersion = "0.1.0-exp-0da0bf8b156e"
val networkCoreChecksum = "274d5549e4918b3be87618b368bcd51a68c9b189e5e4a87ead7b5eaf1c52bcb7"
val verifyNetworkCoreArtifact = tasks.register("verifyNetworkCoreArtifact") {
    group = "verification"
    doLast {
        val dep = dependencies.create("dev.n2k02:networkcore:$networkCoreVersion@aar")
        val original = configurations.detachedConfiguration(dep).apply { isTransitive = false }.singleFile
        val sha = MessageDigest.getInstance("SHA-256").digest(original.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        check(sha == networkCoreChecksum) { "NetworkCore AAR does not match the verified experimental artifact" }
        for (name in listOf("debugCompileClasspath", "debugRuntimeClasspath", "releaseCompileClasspath", "releaseRuntimeClasspath")) {
            val versions = configurations.getByName(name).incoming.resolutionResult.allComponents
                .mapNotNull { it.moduleVersion }
                .filter { it.group == "dev.n2k02" && it.name == "networkcore" }
                .map { it.version }.distinct()
            check(versions == listOf(networkCoreVersion)) { "$name must resolve the verified NetworkCore version: $versions" }
        }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(verifyNetworkCoreArtifact) }

// Exact experimental updater AAR provenance; stable versions retain the original floor.
val verifyExperimentalUpdaterArtifact = tasks.register("verifyExperimentalUpdaterArtifact") {
    group = "verification"
    doLast {
        val version = configurations.getByName("implementation").dependencies
            .single { it.group == "dev.n2k02" && it.name == "updater" }.version
        if (version == "0.1.0-exp-c34ddeea1260") {
            val dep = dependencies.create("dev.n2k02:updater:$version@aar")
            val original = configurations.detachedConfiguration(dep).apply { isTransitive = false }.singleFile
            val digest = MessageDigest.getInstance("SHA-256").digest(original.readBytes())
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            check(digest == "54e84552dbb1dc94c08c0e51deb7ce790ce5b721b00e136792d73d21cf82ba94") {
                "Experimental updater AAR does not match the independently verified Maven artifact"
            }
            ZipFile(original).use { aar ->
                for (abi in listOf("arm64-v8a", "x86_64")) {
                    val entry = aar.getEntry("jni/$abi/libn2k02_updater_metadata.so")
                    check(entry != null && entry.size > 0) { "Updater AAR missing $abi native metadata" }
                }
            }
        }
    }
}
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifyExperimentalUpdaterArtifact)
}


// Provenance of the independently verified grouped Theme AAR and exact resolved classpaths.
val verifyDashboardThemeArtifact = tasks.register("verifyDashboardThemeArtifact") {
    group = "verification"
    doLast {
        val dep = dependencies.create("dev.n2k02:theme:$themeVersion@aar")
        val original = configurations.detachedConfiguration(dep).apply { isTransitive = false }.singleFile
        val digest = MessageDigest.getInstance("SHA-256").digest(original.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        check(digest == themeChecksum) { "Grouped Theme AAR mismatch" }
    }
}
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifyDashboardThemeArtifact)
}
