plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
 namespace = "tech.semanty.phonebridge"
 compileSdk = 35
 defaultConfig { applicationId = "tech.semanty.phonebridge.installfix"; minSdk = 26; targetSdk = 32; versionCode = 8; versionName = "2.2.1" }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget = "17" }
 packaging { jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/libtunnelclient.so" } }
}
dependencies {
 implementation("androidx.core:core-ktx:1.15.0")
 implementation("androidx.activity:activity-ktx:1.10.0")
 implementation("org.nanohttpd:nanohttpd:2.3.1")
 testImplementation("junit:junit:4.13.2")
}
