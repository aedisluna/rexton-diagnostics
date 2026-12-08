plugins { id("com.android.application"); id("org.jetbrains.kotlin.plugin.compose") }
android {
 namespace = "dev.rexton.app"; compileSdk = 36
 defaultConfig { applicationId = "dev.rexton.diagnostics"; minSdk = 34; targetSdk = 36; versionCode = 44; versionName = "0.21.0" }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 sourceSets.getByName("main").assets.directories.add("../test-data")
 buildFeatures { compose = true; buildConfig = true }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
 implementation(project(":core")); implementation(project(":transport-android"))
 implementation("com.google.code.gson:gson:2.11.0")
 implementation(platform("androidx.compose:compose-bom:2026.01.00"))
 implementation("androidx.compose.ui:ui"); implementation("androidx.compose.material3:material3")
 implementation("androidx.activity:activity-compose:1.12.4")
 implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
 implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
 implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
 testImplementation("junit:junit:4.13.2"); testImplementation("org.json:json:20240303")
}
