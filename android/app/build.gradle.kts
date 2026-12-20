// SPDX-License-Identifier: AGPL-3.0-or-later
//
// The Simple APB Android app. One module, no code generation besides Room.
//
// Release signing: the key comes from environment variables or
// ~/.gradle/gradle.properties, never from this repository:
//   SIMPLEAPB_KEYSTORE, SIMPLEAPB_KEYSTORE_PASSWORD, SIMPLEAPB_KEY_ALIAS, SIMPLEAPB_KEY_PASSWORD
// Use the same key as 0.6 so the app updates in place.

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

fun secret(name: String): String? =
    System.getenv(name)?.takeIf { it.isNotBlank() }
        ?: (project.findProperty(name) as String?)?.takeIf { it.isNotBlank() }

android {
    namespace = "org.simpleapb.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.simpleapb.app"
        minSdk = 26
        targetSdk = 37
        versionCode = 701
        versionName = "0.7.1"
    }

    signingConfigs {
        secret("SIMPLEAPB_KEYSTORE")?.let { store ->
            create("release") {
                storeFile = file(store)
                storePassword = secret("SIMPLEAPB_KEYSTORE_PASSWORD")
                keyAlias = secret("SIMPLEAPB_KEY_ALIAS")
                keyPassword = secret("SIMPLEAPB_KEY_PASSWORD") ?: storePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.let { signingConfig = it }
            vcsInfo.include = false
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    debugImplementation(libs.compose.ui.tooling)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.guava)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.work.runtime)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.media3.datasource.okhttp)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}
