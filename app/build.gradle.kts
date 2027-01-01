plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lzzyha.rcam"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.lzzyha.rcam"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    // Diagnostic-only flavors: same code, different applicationId, used to test whether
    // the vivo HAL gates the ultra-wide physical stream purely on the caller package name.
    // Install side-by-side; the main app (com.lzzyha.rcam) is untouched.
    flavorDimensions += "identity"
    productFlavors {
        create("plain") {
            dimension = "identity"
            applicationId = "com.lzzyha.rcam"
        }
        // com.vivo.camera2pd is in the HAL appType whitelist (appType=17) and is NOT
        // installed on this device, so installing under this id cannot clash with or
        // replace a real system app.
        create("spoofpd") {
            dimension = "identity"
            applicationId = "com.vivo.camera2pd"
            versionNameSuffix = "-spoofpd"
        }
        create("spoofeng") {
            dimension = "identity"
            applicationId = "com.iqoo.engineermode"
            versionNameSuffix = "-spoofeng"
        }
        // NOTE: test.com.vivo.yzz.cameratestforapi2 (also appType=17) was tried and
        // REJECTED by vivo's security guard: am start fails with "unknown error code 102"
        // even after pm enable. com.vivo.camera2pd above is the verified working id.
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    val cameraX = "1.3.4"
    implementation("androidx.camera:camera-core:$cameraX")
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-video:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")

    implementation("com.google.zxing:core:3.5.3")

    testImplementation("junit:junit:4.13.2")
}