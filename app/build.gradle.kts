plugins {
    id("com.android.application") version "9.5.3"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10"
}

android {
    namespace = "io.github.josuegalre.island"
    compileSdk = 37
    defaultConfig {
        minSdk = 30
        targetSdk = 36
        versionCode = 15
        versionName = "0.7.0"
    }
    val keys = file("${System.getProperty("user.home")}/.android/openchamber-island")
    val releaseKey = if (keys.resolve("release.p12").isFile) signingConfigs.create("island") {
        storeFile = keys.resolve("release.p12")
        storePassword = keys.resolve("storepass").readText().trim()
        keyAlias = "island"
        keyPassword = storePassword
    } else null
    buildTypes.getByName("release") {
        signingConfig = releaseKey
        isMinifyEnabled = true
        isShrinkResources = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "../vendor/essentials/consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        aidl = true
        compose = true
        buildConfig = true
    }
    bundle {
        language {
            enableSplit = false
        }
    }
    sourceSets["main"].apply {
        aidl.directories.add("../vendor/essentials/aidl")
        kotlin.directories.addAll(listOf("../vendor/essentials/java", "../vendor/essentials/compose"))
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.savedstate:savedstate:1.4.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-sse:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
