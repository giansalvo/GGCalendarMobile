plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "io.github.giansalvo.ggcalendar.core.notifications"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        minSdk = 26
        // -PenableFullScreen=false (the Google Play build) removes the full-screen alarm: no permission in the manifest (see
        // :app) and no code, rows or questions about it. Without the property, or with true, nothing changes.
        val fullScreen = providers.gradleProperty("enableFullScreen").orNull != "false"
        buildConfigField("boolean", "FULL_SCREEN", fullScreen.toString())
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Robolectric downloads Android at test time: on Windows trust the system certificates (HTTPS inspection
        // by antivirus software would otherwise fail the download).
        if (System.getProperty("os.name").startsWith("Windows")) {
            unitTests.all { it.systemProperty("javax.net.ssl.trustStoreType", "Windows-ROOT") }
        }
    }
    // The library has no targetSdk of its own: lint must judge the permissions against the app's.
    lint { targetSdk = 37 }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:data"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.hilt.navigation.compose)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
}
