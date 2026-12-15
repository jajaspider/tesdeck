plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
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
        aidl = true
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

    val shizukuVersion = "13.1.5"
    implementation("dev.rikka.shizuku:api:$shizukuVersion")
    implementation("dev.rikka.shizuku:provider:$shizukuVersion")
}
