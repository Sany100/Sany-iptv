import java.net.URL
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Firebase is enabled when app/google-services.json is supplied (local file or CI secret).
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

// The Firebase config currently registers the mobile package only.
// Skip Google Services processing for the separate Android TV package.
tasks.configureEach {
    if (name.startsWith("processTv") && name.endsWith("GoogleServices")) {
        enabled = false
    }
}

// Bundle the pinned Live Sports provider inside every APK so first launch can
// install it locally without waiting for a provider download.
val playZtvAssetsDir = layout.buildDirectory.dir("generated/liveSportsAssets")
val bundlePlayZtvProvider by tasks.registering {
    val bundledPackage = playZtvAssetsDir.map { it.file("live_sports/PlayZTVProvider.cs3") }
    outputs.file(bundledPackage)
    doLast {
        val output = bundledPackage.get().asFile
        output.parentFile.mkdirs()
        val packageUrl = "https://raw.githubusercontent.com/NivinCNC/CNCVerse-Cloud-Stream-Extension/9d1a6bccb5f04342a864e15da4378881e275f92a/PlayZTVProvider.cs3"
        val expectedSha256 = "4a7ec94e922bbaee32f159d2cb6a514050fee550e6f4e50f521078d556e11429"
        URL(packageUrl).openStream().use { input ->
            output.outputStream().buffered().use { destination -> input.copyTo(destination) }
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(output.readBytes()).joinToString("") { "%02x".format(it) }
        check(digest == expectedSha256) { "Bundled PlayZTVProvider checksum mismatch: $digest" }
    }
}

android {
    namespace = "com.sany.iptv"
    compileSdk = 36

    val releaseStoreFile = System.getenv("SANY_KEYSTORE_PATH")
    val releaseStorePassword = System.getenv("SANY_KEYSTORE_PASSWORD")
    val releaseKeyAlias = System.getenv("SANY_KEY_ALIAS")
    val releaseKeyPassword = System.getenv("SANY_KEY_PASSWORD")

    signingConfigs {
        create("release") {
            if (!releaseStoreFile.isNullOrBlank()) {
                storeFile = file(releaseStoreFile)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    sourceSets.getByName("main").java.srcDir("../cloudstream-original/AniLight/src/main/kotlin")
    sourceSets.getByName("main").assets.srcDir(playZtvAssetsDir.get().asFile)

    defaultConfig {
        minSdk = 29
        targetSdk = 35
        versionCode = providers.gradleProperty("APP_VERSION_CODE").orElse("452000").get().toInt()
        versionName = providers.gradleProperty("APP_VERSION_NAME").orElse("1.2.452-TV").get()
        manifestPlaceholders["appLabel"] = "SANY IPTV Android TV"
    }

    flavorDimensions += "device"
    productFlavors {
        // Keep the standard application ID for the Android phone release.
        create("mobile") {
            dimension = "device"
            manifestPlaceholders["appLabel"] = "SANY IPTV"
        }
        create("tv") {
            dimension = "device"
            applicationIdSuffix = ".tv"
            // Android TV supports Android 7.0 (API 24) and newer.
            // This flavor-only override leaves the mobile minimum SDK unchanged.
            minSdk = 24
            manifestPlaceholders["appLabel"] = "SANY IPTV Android TV"
        }
    }

    // Flavor source sets exist only after productFlavors have been declared.
    // Keep the app entrypoint and UI implementation physically separate per APK.
    sourceSets.getByName("mobile").java.srcDir("src/mobile/java")
    sourceSets.getByName("tv").java.srcDir("src/tv/java")

    buildTypes {
        release {
            isMinifyEnabled = false
            if (!releaseStoreFile.isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

tasks.named("preBuild").configure { dependsOn(bundlePlayZtvProvider) }

dependencies {
    implementation(project(":cloudstream-library"))

    if (file("google-services.json").exists()) {
        implementation(platform("com.google.firebase:firebase-bom:34.14.1"))
        implementation("com.google.firebase:firebase-analytics")
        implementation("com.google.firebase:firebase-messaging")
    }
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    add("tvImplementation", "androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.media3:media3-exoplayer:1.9.3")
    implementation("androidx.media3:media3-exoplayer-hls:1.9.3")
    implementation("androidx.media3:media3-exoplayer-dash:1.9.3")
    implementation("androidx.media3:media3-ui:1.9.3")
    implementation("androidx.media3:media3-datasource-okhttp:1.9.3")
    implementation("commons-net:commons-net:3.11.1")
    implementation("com.github.Blatzar:NiceHttp:0.4.18")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    // CloudStream plugin DEX files resolve Gson through the host app classloader.
    // Package Gson explicitly so plugin references such as com.google.gson.JsonParser resolve at runtime.
    implementation("com.google.code.gson:gson:2.13.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}

// TV CI compile SDK is pinned to the currently available Android 36 platform.
