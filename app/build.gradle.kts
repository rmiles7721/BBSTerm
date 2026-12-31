plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "net.shadowscope.bbsterm"
    compileSdk = 37

    defaultConfig {
        applicationId = "net.shadowscope.bbsterm"
        minSdk = 26          // Android 8.0
        targetSdk = 37       // Android 17
        versionCode = 14
        versionName = "0.7.0"
    }

    // A fixed debug key kept in the project, so every debug build (Android
    // Studio, GitHub Actions or anywhere else) installs over the previous one.
    // Not a secret: it only signs debug builds.  Use your own key for releases.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")

    implementation("org.connectbot:sshlib:2.2.53")     // SSH, from ConnectBot

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
    testImplementation("org.apache.sshd:sshd-core:2.21.0")     // an SSH server for the tests
}
