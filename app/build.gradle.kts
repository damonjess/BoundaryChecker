plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.boundarychecker"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.boundarychecker"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    // Ship the SQLite asset untouched so it can be opened with SQLiteDatabase
    androidResources {
        noCompress += "db"
    }
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)

    // 1. MapLibre Native Android SDK (renders the map and polygon layers)
    // Note: Uses Vulkan by default. If your Android Emulator crashes on launch,
    // swap "android-sdk" for "android-sdk-opengl".
    implementation("org.maplibre.gl:android-sdk:13.7.1")

    // 2. Google Play Services Location (live GPS coordinates + accuracy in metres)
    implementation("com.google.android.gms:play-services-location:21.3.0")

    // 3. JTS Core (accurate point-in-polygon geometry maths, including holes)
    implementation("org.locationtech.jts:jts-core:1.20.0")

    // 4. Coroutines for background DB copy + spatial queries
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
