plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Link measurement only. Its own applicationId, so installing it never touches Nerv SOS.
android {
    namespace = "com.nervtech.probe"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.nervtech.probe"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.google.android.gms:play-services-nearby:19.3.0")
    testImplementation("junit:junit:4.13.2")
}
