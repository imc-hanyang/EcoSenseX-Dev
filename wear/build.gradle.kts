plugins { alias(libs.plugins.android.application) }

android {
    namespace = "com.example.healthdatacollector.wear"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.example.healthdatacollector"
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}
dependencies {
    implementation("androidx.health:health-services-client:1.1.0")
    implementation("com.google.android.gms:play-services-wearable:20.0.1")
    implementation("androidx.work:work-runtime-ktx:2.11.1")
}
