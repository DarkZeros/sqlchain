plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The end-to-end tests against the minified build (android/e2e.sh).
val minifiedE2e = providers.gradleProperty("sqlchain.e2e.minified").orNull == "true"

android {
    namespace = "org.sqlchain.messenger"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.sqlchain.messenger"
        minSdk = 26
        targetSdk = 34
        versionCode = 5
        versionName = "0.4.0"
        // The app starts on the main network (org.sqlchain.core.Network, seed sqlchain.darkzeros.mooo.com).
        // This is the address the "Custom" network offers first: the emulator reaches the development
        // machine at 10.0.2.2, where node 1 of `./sqlchain.py local` listens.
        buildConfigField("String", "DEFAULT_NODE", "\"http://10.0.2.2:8401\"")
        // End-to-end tests on a device, against a live network: android/e2e.sh (docs/ANDROID.md §2).
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        // R8 shrinks, optimizes and renames the code, and unused resources go too. What it must
        // keep is in proguard-rules.pro; the libraries bring their own rules.
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // The release build, signed with the debug key: not debuggable, so Compose and the crypto
        // run at full speed, and it updates a debug install of org.sqlchain.messenger in place,
        // keeping its key and data (a release key would need an uninstall). It follows release:
        // whatever optimization release gets, staging gets too.
        create("staging") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
        // The end-to-end tests clear the app's key and data, and the app is uninstalled after them:
        // they run against this copy, its own app (org.sqlchain.messenger.e2e), never against an
        // installed messenger. With -Psqlchain.e2e.minified=true (e2e.sh does both) it is built
        // as staging is: R8, not debuggable. e2e-rules.pro keeps what only the tests call.
        create("e2e") {
            if (minifiedE2e) {
                initWith(getByName("staging"))
                proguardFile("e2e-rules.pro")
                testProguardFile("e2e-test-rules.pro")
            } else {
                initWith(getByName("debug"))
            }
            applicationIdSuffix = ".e2e"
            matchingFallbacks += if (minifiedE2e) "release" else "debug"
        }
    }
    testBuildType = "e2e"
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
    testImplementation("org.json:json:20240303")               // the real one: android.jar's is a stub

    // End-to-end tests on a device or emulator (android/e2e.sh). Espresso 3.6 fails on API 37.
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation(kotlin("test"))
}
