plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.legacy.kapt)

}

android {


    namespace = "com.alex.android_telemetry"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    defaultConfig {
        applicationId = "com.alex.android_telemetry"
        minSdk = 24
        targetSdk = 36
        versionCode = 19
        versionName = "1.19"



        // Google Play 16 KB page size mitigation:
        // publish only 64-bit native libraries in release bundle.
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField(
            "String",
            "ANDROID_REGISTER_KEY",
            "\"${project.findProperty("ANDROID_REGISTER_KEY") as String? ?: ""}\""
        )
    }

    // The app supports switching its UI language independently of the OS.
    // Deliver both language resources with every Play installation.
    bundle {
        language {
            enableSplit = false
        }
    }

    flavorDimensions += "platform"

    productFlavors {
        create("gms") {
            dimension = "platform"
            buildConfigField("boolean", "USES_GMS_ACTIVITY_RECOGNITION", "true")
            buildConfigField("String", "PLATFORM_SERVICES", "\"gms\"")
        }
        create("aosp") {
            dimension = "platform"
            applicationIdSuffix = ".aosp"
            versionNameSuffix = "-aosp"
            buildConfigField("boolean", "USES_GMS_ACTIVITY_RECOGNITION", "false")
            buildConfigField("String", "PLATFORM_SERVICES", "\"aosp\"")
        }
    }

    buildTypes {
        release {
            // Keep the existing Google Play / normal release behavior unchanged.
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }

        create("oemRelease") {
            // Dedicated protected build for OEM/AOSP engineering tests.
            // This does NOT change the existing "release" build type used by GMS/Google Play.
            initWith(getByName("release"))

            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true

            // Engineering-test signing only. The APK is installable directly on the IDH device.
            // Do not use this signing setup for production distribution.
            signingConfig = signingConfigs.getByName("debug")

            matchingFallbacks += listOf("release")

            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

// A Google Play release must retain the working registration configuration.
// Never log the registration key or commit its value to source control.
val registrationKeyForRelease = providers.gradleProperty("ANDROID_REGISTER_KEY")
val verifyGmsReleaseRegistrationConfig by tasks.registering {
    doLast {
        check(!registrationKeyForRelease.orNull.isNullOrBlank()) {
            "ANDROID_REGISTER_KEY is missing: refusing to build a Google Play release."
        }
    }
}
tasks.matching { it.name == "preGmsReleaseBuild" }.configureEach {
    dependsOn(verifyGmsReleaseRegistrationConfig)
}

dependencies {
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.datetime)
    "gmsImplementation"(libs.play.services.location)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    kapt(libs.androidx.room.compiler)

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")

    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.startup:startup-runtime:1.1.1")

    val cameraxVersion = "1.4.0"

    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-video:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")

    implementation("com.google.mlkit:face-detection:16.1.7")


    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("androidx.media3:media3-transformer:1.4.1")

    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")


}


kapt {
    arguments {
        arg("room.schemaLocation", "$projectDir/schemas")
    }
}
