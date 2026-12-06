plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.nathanhanapps.nebulathemestudio"
    // 37: io.github.libxposed:service 102 requires it (targetSdk stays 36).
    compileSdk = 37

    defaultConfig {
        applicationId = "com.nathanhanapps.nebulathemestudio"
        minSdk = 31
        targetSdk = 36
        versionCode = 3
        versionName = "1.1.1"

        // Nubia/ZTE devices are all arm64; skip bundling other ABIs' native libs.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // Release signing comes from CI secrets (see .github/workflows/release.yml), never from
    // values checked into this file. A local assembleRelease without these env vars set simply
    // produces an unsigned APK.
    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("RELEASE_KEYSTORE_PATH")
            if (keystorePath != null) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("RELEASE_KEY_ALIAS") ?: "key1"
                keyPassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (System.getenv("RELEASE_KEYSTORE_PATH") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    androidResources {
        // Overlay APKs are copied byte-for-byte into generated themes; clock fonts are read directly from the APK.
        noCompress += listOf("apk", "ttf")
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/DEPENDENCIES",
            "META-INF/LICENSE",
            "META-INF/LICENSE.txt",
            "META-INF/NOTICE",
            "META-INF/NOTICE.txt",
        )
        // Module entry list, module.prop and scope.list for the libxposed (API 102) loader.
        resources.merges += "META-INF/xposed/*"
    }
}

dependencies {
    implementation(project(":core-glass"))
    implementation(project(":core-porter"))
    implementation(project(":xposed-hooks"))
    // Talks to LSPosed / Vector from the app: module status and the remote preferences the hooks read.
    implementation("io.github.libxposed:service:102.0.0")
    // Library classes for R8 only (the hooks' XposedModule entry); never imported from :app code.
    compileOnly("io.github.libxposed:api:102.0.0")
    // Offline QR encoder for the Support (WeChat Pay) code in About.
    implementation("com.google.zxing:core:3.5.3")
    // Liquid Glass backdrop effects for the app's own controls (Kyant0/AndroidLiquidGlass, Apache-2.0); UI only.
    implementation("io.github.kyant0:backdrop:2.0.0")
    implementation("io.github.kyant0:shapes:1.2.1")

    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.2")

    implementation(platform("androidx.compose:compose-bom:2025.08.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")

    testImplementation("junit:junit:4.13.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
