plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.allinone.docs"
    compileSdk = 34
    defaultConfig { applicationId = "com.allinone.docs"; minSdk = 24; targetSdk = 34; versionCode = 1; versionName = "1.0" }
    buildFeatures { compose = true }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.14" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    // Fixed signing key stored in the repo (no GitHub secrets needed) so every build has the same signature
    // and new versions can be installed over old ones. NOTE: this key is not secret - fine for personal use,
    // but use a private key if you ever publish the app on Google Play.
    signingConfigs {
        create("release") {
            storeFile = file("pager-release.jks"); storePassword = "pagerapp"
            keyAlias = "pager"; keyPassword = "pagerapp"
        }
    }
    buildTypes {
        release { signingConfig = signingConfigs.getByName("release") }
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
