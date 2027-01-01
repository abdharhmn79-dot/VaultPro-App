plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.vault.secure"
    compileSdk = 35
    defaultConfig { applicationId = "com.vault.secure"; minSdk = 29; targetSdk = 35; versionCode = 4; versionName = "4.0" }
    // مفتاح ثابت حتى تُثبَّت التحديثات فوق النسخة القديمة دون حذف بياناتها
    signingConfigs { getByName("debug") {
        storeFile = rootProject.file("vault.p12"); storeType = "pkcs12"
        storePassword = "android"; keyAlias = "androiddebugkey"; keyPassword = "android"
    } }
    buildFeatures { compose = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
}
