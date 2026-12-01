plugins { id("com.android.library") }
android {
 namespace = "dev.rexton.transport"; compileSdk = 36
 defaultConfig { minSdk = 34 }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies { api(project(":core")); implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2") }
