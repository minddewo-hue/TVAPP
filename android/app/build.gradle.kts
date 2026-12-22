plugins {
    id("com.android.application")
}

val repoRoot: File = rootProject.projectDir.parentFile
val deployProps = mutableMapOf<String, String>()
val deployPropsFile = File(repoRoot, "local.properties")
if (deployPropsFile.isFile) {
    deployPropsFile.readLines(Charsets.UTF_8).forEach { rawLine ->
        val trimmed = rawLine.trim()
        if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
            val idx = trimmed.indexOf('=')
            if (idx > 0) {
                val k = trimmed.substring(0, idx).trim()
                val v = trimmed.substring(idx + 1).trim()
                deployProps[k] = v
            }
        }
    }
}

fun propOrEnv(envName: String, propName: String, fallback: String = ""): String {
    val envVal = System.getenv(envName)?.trim()
    if (!envVal.isNullOrEmpty()) return envVal
    val propVal = deployProps[propName]?.trim()
    if (!propVal.isNullOrEmpty()) return propVal
    return fallback
}

fun propOrEnvRaw(envName: String, propName: String, fallback: String = ""): String {
    val envVal = System.getenv(envName)
    if (!envVal.isNullOrEmpty()) return envVal
    val propVal = deployProps[propName]
    if (!propVal.isNullOrEmpty()) return propVal
    return fallback
}

fun escapeJavaString(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

fun resolveRepoFile(path: String): File {
    val candidate = File(path)
    return if (candidate.isAbsolute) candidate else File(repoRoot, path)
}

val baseVersionCode = 35
val baseVersionName = "0.21.6"
val overrideVersionCode = (project.findProperty("versionCodeOverride") as? String)?.toIntOrNull()
val overrideVersionName = (project.findProperty("versionNameOverride") as? String)?.takeIf { it.isNotBlank() }

val configuredServerUrl = propOrEnv("TV_SERVER_URL", "tv.server.url", "")
val defaultServerUrl = if (configuredServerUrl.isNotEmpty()) configuredServerUrl else "http://192.168.1.100:8787"
val forceDefaultServer = configuredServerUrl.isNotEmpty()
val updateOrigin = propOrEnv("TV_UPDATE_ORIGIN", "tv.update.origin", "")

val customKeystorePath = propOrEnv("TV_KEYSTORE", "tv.keystore", "")
val debugKeystoreFile = File(System.getProperty("user.home"), ".android/debug.keystore")
val resolvedKeystoreFile = if (customKeystorePath.isNotEmpty()) {
    resolveRepoFile(customKeystorePath)
} else {
    debugKeystoreFile
}
val keyAliasValue = propOrEnv("TV_KEY_ALIAS", "tv.key.alias", "androiddebugkey")
val storePassValue = propOrEnvRaw("TV_STORE_PASS", "tv.store.pass", "android")
val keyPassValue = propOrEnvRaw("TV_KEY_PASS", "tv.key.pass", storePassValue)

android {
    namespace = "com.familytv.player"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.familytv.player"
        minSdk = 23
        targetSdk = 35
        versionCode = overrideVersionCode ?: baseVersionCode
        versionName = overrideVersionName ?: baseVersionName

        buildConfigField("String", "DEFAULT_SERVER_URL", escapeJavaString(defaultServerUrl))
        buildConfigField("boolean", "FORCE_DEFAULT_SERVER", forceDefaultServer.toString())
        buildConfigField("String", "UPDATE_ORIGIN", escapeJavaString(updateOrigin))
    }

    signingConfigs {
        create("configured") {
            if (resolvedKeystoreFile.isFile) {
                storeFile = resolvedKeystoreFile
                storePassword = storePassValue
                keyAlias = keyAliasValue
                keyPassword = keyPassValue
            }
        }
    }

    buildTypes {
        getByName("debug") {
            if (resolvedKeystoreFile.isFile) {
                signingConfig = signingConfigs.getByName("configured")
            }
            isMinifyEnabled = false
        }
        getByName("release") {
            if (resolvedKeystoreFile.isFile) {
                signingConfig = signingConfigs.getByName("configured")
            }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    flavorDimensions += "mode"
    productFlavors {
        create("tv") {
            dimension = "mode"
            applicationId = "com.familytv.player"
            manifestPlaceholders["appLabel"] = "@string/app_name"
            buildConfigField("String", "UPDATE_CHANNEL", "\"family-tv\"")
            buildConfigField("boolean", "KIOSK_MODE", "true")
            buildConfigField("boolean", "DEBUG_BUILD", "false")
        }
        create("tvTest") {
            dimension = "mode"
            applicationId = "com.familytv.player.test"
            versionNameSuffix = "-test"
            manifestPlaceholders["appLabel"] = "Family TV Test"
            buildConfigField("String", "UPDATE_CHANNEL", "\"family-tv-test\"")
            buildConfigField("boolean", "KIOSK_MODE", "true")
            buildConfigField("boolean", "DEBUG_BUILD", "true")
        }
        create("phone") {
            dimension = "mode"
            applicationId = "com.familytv.player.test"
            versionNameSuffix = "-test"
            manifestPlaceholders["appLabel"] = "Family TV Phone Test"
            buildConfigField("String", "UPDATE_CHANNEL", "\"family-tv-phone\"")
            buildConfigField("boolean", "KIOSK_MODE", "false")
            buildConfigField("boolean", "DEBUG_BUILD", "true")
        }
        create("preview") {
            dimension = "mode"
            applicationId = "com.familytv.player.preview"
            versionNameSuffix = "-test"
            manifestPlaceholders["appLabel"] = "Family TV Preview"
            buildConfigField("String", "UPDATE_CHANNEL", "\"family-tv-preview\"")
            buildConfigField("boolean", "KIOSK_MODE", "false")
            buildConfigField("boolean", "DEBUG_BUILD", "true")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

val media3Version = "1.5.1"

dependencies {
    implementation("androidx.annotation:annotation:1.8.2")
    implementation("androidx.media3:media3-common:$media3Version")
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-exoplayer-dash:$media3Version")
    implementation("androidx.media3:media3-datasource-okhttp:$media3Version")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
