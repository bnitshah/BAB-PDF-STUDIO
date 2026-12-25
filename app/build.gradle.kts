plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }

android {
    namespace = "com.bab.pdfstudio"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.bab.pdfstudio"
        minSdk = 24
        targetSdk = 34
        versionCode = 2
        versionName = "1.1"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    // The signing key and password are not stored in this repository (see README)
    val keyPasswordValue = System.getenv("BAB_KEYSTORE_PASSWORD")
        ?: providers.gradleProperty("BAB_KEYSTORE_PASSWORD").orNull
    if (file("bab.jks").exists() && !keyPasswordValue.isNullOrEmpty()) {
        val office = signingConfigs.create("office") {
            storeFile = file("bab.jks")
            storePassword = keyPasswordValue
            keyAlias = "bab"
            keyPassword = keyPasswordValue
        }
        buildTypes.getByName("release").signingConfig = office
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    lint { checkReleaseBuilds = false }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
}
