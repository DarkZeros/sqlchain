plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "org.sqlchain.messenger"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.sqlchain.messenger"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "0.2.0"
        // The app starts on the main network (org.sqlchain.core.Network, seed sqlchain.darkzeros.mooo.com).
        // This is the address the "Custom" network offers first: the emulator reaches the development
        // machine at 10.0.2.2, where node 1 of `./sqlchain.py local` listens.
        buildConfigField("String", "DEFAULT_NODE", "\"http://10.0.2.2:8401\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
        compose = true
        buildConfig = true
    }
    packaging {
        resources {
            excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/{AL2.0,LGPL2.1}")
        }
    }
}

dependencies {
    // Android has org.json built in.
    implementation(project(":core")) { exclude(group = "org.json", module = "json") }

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.google.zxing:core:3.5.3")              // QR code of the address

    // JVM tests of the app's own logic (./gradlew :app:testDebugUnitTest); the core has its own.
    testImplementation(kotlin("test"))
}
