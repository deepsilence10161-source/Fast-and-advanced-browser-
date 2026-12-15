import java.util.Properties

plugins {
    id("com.android.application")
}

// User-controlled local properties and CI environment are deliberately not checked in.
val signingProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}
fun signingValue(env: String, property: String): String? =
    System.getenv(env)?.takeIf { it.isNotBlank() }
        ?: signingProperties.getProperty(property)?.takeIf { it.isNotBlank() }

val releaseStore = signingValue("GF_RELEASE_KEYSTORE_PATH", "storeFile")
val releaseStorePassword = signingValue("GF_RELEASE_STORE_PASSWORD", "storePassword")
val releaseKeyPassword = signingValue("GF_RELEASE_KEY_PASSWORD", "keyPassword")
val releaseFields = listOf(releaseStore, releaseStorePassword, releaseKeyPassword)
if (releaseFields.any { it != null } && releaseFields.any { it == null }) {
    throw GradleException("Release signing configuration is incomplete; no signing values were displayed.")
}

val debugStore = System.getenv("GF_DEBUG_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
val debugStorePassword = System.getenv("GF_DEBUG_STORE_PASSWORD")?.takeIf { it.isNotBlank() }
val debugKeyPassword = System.getenv("GF_DEBUG_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
val debugFields = listOf(debugStore, debugStorePassword, debugKeyPassword)
if (debugFields.any { it != null } && debugFields.any { it == null }) {
    throw GradleException("Debug signing configuration is incomplete; no signing values were displayed.")
}

android {
    namespace = "com.gfbrowser"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.gfbrowser"
        minSdk = 26
        targetSdk = 37
        versionCode = 4
        versionName = "1.2.1"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        if (releaseFields.all { it != null }) {
            create("userRelease") {
                storeFile = file(requireNotNull(releaseStore))
                storePassword = releaseStorePassword
                keyAlias = "mab"
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
        if (debugFields.all { it != null }) {
            create("legacyDebug") {
                storeFile = file(requireNotNull(debugStore))
                storePassword = debugStorePassword
                keyAlias = "gf-debug"
                keyPassword = debugKeyPassword
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Unsigned if absent. A production APK must be signed separately with
            // the user-supplied key and a verified legacy signing lineage.
            signingConfig = signingConfigs.findByName("userRelease")
        }
        debug {
            signingConfigs.findByName("legacyDebug")?.let { signingConfig = it }
        }
        // Isolated, non-production benchmark build. It trusts a per-run local
        // test CA only for localhost and has a separate application ID.
        create("ciBenchmark") {
            initWith(getByName("release"))
            applicationIdSuffix = ".cibench"
            isDebuggable = false
            signingConfig = signingConfigs.findByName("legacyDebug") ?: signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/DEPENDENCIES")
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.security:security-crypto:1.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // Tree parser only; no reflection or runtime-generated serializers.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
}
