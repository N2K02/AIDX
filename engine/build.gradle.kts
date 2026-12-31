plugins { id("com.android.library") }

android {
    namespace = "com.aidx.engine"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        externalNativeBuild { cmake { arguments += listOf("-DCMAKE_BUILD_TYPE=Release", "-DANDROID_STL=c++_static") } }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
    lint { disable += "UnsafeOptInUsageError" }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val media3Version = providers.gradleProperty("media3Version").get()

dependencies {
    api("androidx.media3:media3-exoplayer:$media3Version")
    testImplementation("junit:junit:4.13.2")
}
