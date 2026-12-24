plugins {
    id("com.android.library")
}

android {
    namespace = "dev.nebula.glass.hook"
    compileSdk = 36

    defaultConfig {
        minSdk = 31
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core-glass"))
    // Modern Xposed API (libxposed), provided by LSPosed / Vector at run time.
    compileOnly("io.github.libxposed:api:102.0.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250107")
}
