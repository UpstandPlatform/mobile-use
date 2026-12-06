plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "org.mobileuse.companion"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.mobileuse.companion"
        minSdk = 34
        targetSdk = 36
        versionCode = providers.gradleProperty("mobileUseVersionCode").map(String::toInt).getOrElse(1)
        versionName = providers.gradleProperty("mobileUseVersion").getOrElse("0.1.0-dev")
    }

    buildFeatures { compose = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.09.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.camera:camera-core:1.4.2")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.ktor:ktor-server-core:3.6.2")
    implementation("io.ktor:ktor-server-cio:3.6.2")
    implementation("io.ktor:ktor-server-websockets:3.6.2")
    testImplementation("junit:junit:4.13.2")
}
