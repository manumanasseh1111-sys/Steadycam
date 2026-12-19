plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.steadycam"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.steadycam"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    // OnePlus/OxygenOS may restrict auxiliary-camera access by package name.
    // Keep the standard app ID for general devices and provide a OnePlus-compatible
    // run variant using the package name commonly allowed for auxiliary cameras.
    flavorDimensions += "cameraAccess"
    productFlavors {
        create("standard") {
            dimension = "cameraAccess"
        }
        create("onePlusAux") {
            dimension = "cameraAccess"
            applicationId = "org.codeaurora.snapcam"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.exifinterface)

    // CameraX dependencies
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.camera.video)

    // On-device AI (bundled offline ML Kit models)
    implementation(libs.mlkit.obj.detection)
    implementation(libs.mlkit.face.detection)
    implementation(libs.mlkit.pose.detection)
    implementation(libs.mlkit.segmentation.selfie)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}