plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "tech.semanty.phonebridge"
    compileSdk = 35
    defaultConfig { applicationId = "tech.semanty.phonebridge"; minSdk = 26; targetSdk = 32; versionCode = 2; versionName = "1.1.0" }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.10.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
}
