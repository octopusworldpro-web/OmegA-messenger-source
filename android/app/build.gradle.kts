import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.omega.messenger"
    compileSdk = 35

    buildFeatures {
        buildConfig = true
    }

    val betaPassword = System.getenv("BETA_ACCESS_PASSWORD").orEmpty()
    val betaPasswordHash = if (betaPassword.isNotEmpty()) {
        MessageDigest.getInstance("SHA-256")
            .digest(betaPassword.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    } else ""

    defaultConfig {
        buildConfigField("String", "BETA_ACCESS_PASSWORD_SHA256", "\"$betaPasswordHash\"")
        applicationId = "com.omega.messenger"
        minSdk = 30
        targetSdk = 35
        versionCode = providers.gradleProperty("APP_VERSION_CODE").orElse("1").get().toInt()
        versionName = providers.gradleProperty("APP_VERSION_NAME").orElse("0.1.3-beta.1").get()
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++20")
                arguments += listOf("-DANDROID_STL=c++_shared")
            }
        }
    }

    signingConfigs {
        create("stable") {
            storeFile = file("omega-release.jks")
            storePassword = System.getenv("ANDROID_SIGNING_PASSWORD") ?: ""
            keyAlias = "omega-messenger"
            keyPassword = System.getenv("ANDROID_SIGNING_PASSWORD") ?: ""
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // Keep native Node.js out of a universal APK: users download only their device ABI.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a")
            isUniversalApk = false
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("stable")
        }
        debug {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("stable")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
