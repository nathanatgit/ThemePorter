plugins {
    id("com.android.library")
}

android {
    namespace = "com.nathanhanapps.nebulaThemePorter"
    compileSdk = 36

    defaultConfig {
        minSdk = 31
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        noCompress += "apk"
    }
}

dependencies {
    implementation(project(":core-glass"))
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("net.dongliu:apk-parser:2.6.10")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250107")
}
