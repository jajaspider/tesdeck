import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val isPublicBuild = (project.findProperty("tesdeckPublicBuild")?.toString()?.toBoolean() == true) ||
    gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (!isPublicBuild && f.isFile) {
        f.inputStream().use { load(it) }
    }
}

fun localPropString(key: String, defaultValue: String = ""): String {
    if (isPublicBuild) return defaultValue
    val raw = localProps.getProperty(key, defaultValue) ?: defaultValue
    return raw.replace("\\", "\\\\").replace("\"", "\\\"")
}

android {
    namespace = "com.tesdeck.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tesdeck.app"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.2.0"

        // Optional local-only defaults from gitignored local.properties (empty in public builds)
        buildConfigField("String", "DEFAULT_TLS_DOMAIN", "\"${localPropString("tesdeck.tls.domain")}\"")
        buildConfigField("String", "DEFAULT_TLS_CERT_URL", "\"${localPropString("tesdeck.tls.certUrl")}\"")
        buildConfigField("String", "DEFAULT_TLS_CERT_TOKEN", "\"${localPropString("tesdeck.tls.certToken")}\"")
        buildConfigField("String", "DEFAULT_TLS_PASSWORD", "\"${localPropString("tesdeck.tls.password")}\"")
        buildConfigField("int", "DEFAULT_TLS_PORT", (localProps.getProperty("tesdeck.tls.port")?.toIntOrNull() ?: 8443).toString())
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            // Share the tested Phase 1 android-server core directly without duplication
            java.srcDirs("src/main/java", "../../android-server/src")
            assets.srcDirs("src/main/assets", layout.buildDirectory.dir("generated/webAssets"))
        }
    }
}

val syncWebAssets by tasks.registering(Copy::class) {
    val webDistDir = rootProject.file("../web-client/dist")
    from(webDistDir)
    into(layout.buildDirectory.dir("generated/webAssets/web"))
    doFirst {
        if (!webDistDir.exists() || webDistDir.listFiles().isNullOrEmpty()) {
            throw GradleException(
                "web-client/dist not found. Run 'cd web-client && npm run build' before building the APK."
            )
        }
    }
}

tasks.named("preBuild").configure {
    dependsOn(syncWebAssets)
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Built-in Android 11+ Wireless ADB pairing & client
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("com.github.MuntashirAkon:sun-security-android:1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
}
