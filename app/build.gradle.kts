plugins {
    id("com.android.application")
}

android {
    namespace = "com.getime.v1"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.getime.v1"
        minSdk = 36
        targetSdk = 37
        versionCode = 4
        versionName = "2.2.0"
    }

    // OS-58: Supports environment-variable signing credentials with zero-config local fallback
    signingConfigs {
        create("release") {
            val envPath = System.getenv("GETIME_KEYSTORE_PATH")
            storeFile = if (!envPath.isNullOrBlank()) file(envPath) else rootProject.file("keystore/getime-v1.jks")
            storePassword = System.getenv("GETIME_KEYSTORE_PASSWORD") ?: "getimev1"
            keyAlias = System.getenv("GETIME_KEY_ALIAS") ?: "getime"
            keyPassword = System.getenv("GETIME_KEY_PASSWORD") ?: "getimev1"
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
            // OS-63: Strip VCS metadata from release APK
            vcsInfo {
                include = false
            }
        }
        getByName("debug") {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    // OS-63: Also exclude top-level kotlin/*.kotlin_builtins (saves ~31.5 KB)
    packaging {
        resources {
            excludes += listOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/*.kotlin_module",
                "kotlin/*.kotlin_builtins",
                "kotlin/**/*.kotlin_builtins",
                "DebugProbesKt.bin"
            )
        }
    }

    // OS-62: Re-enable release lint checks (fail fast on real errors)
    lint {
        abortOnError = true
        checkReleaseBuilds = true
        disable += setOf(
            "ExpiredTargetSdkVersion",
            "GradleDependency",
            "AndroidGradlePluginVersion"
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
