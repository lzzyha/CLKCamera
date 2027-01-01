plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lzzyha.rcam"
    compileSdk = 34

    defaultConfig {
        // Shipping identity. The vivo HAL gates the ultra-wide physical stream on the
        // caller package name, so the app ships as com.vivo.camera2pd (see the flavor
        // block below and docs/交接.md §8). The Kotlin namespace stays com.lzzyha.rcam.
        applicationId = "com.vivo.camera2pd"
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

    // Identity flavors: identical code, different applicationId.
    //
    // ★ spoofpd is the SHIPPING identity (user decision, 2027-01-01). The vivo camera HAL
    // gates the ultra-wide physical stream on the caller package name: under
    // com.lzzyha.rcam every 0.6x frame is painted black (avgY=0, U/V pinned at 128), while
    // com.vivo.camera2pd — HAL appType=17 whitelist, not preinstalled on this device — gets
    // a real picture from the very same request. Evidence: docs/交接.md §8.
    //
    // `plain` is kept ONLY as an A/B control for that gate; it is not a shipping build.
    // Android Studio / `assembleDebug` pick the first declared flavor, so spoofpd is first.
    flavorDimensions += "identity"
    productFlavors {
        create("spoofpd") {
            dimension = "identity"
            applicationId = "com.vivo.camera2pd"
            isDefault = true
        }
        // Control group: ultra-wide is black under this id. Do not ship it.
        create("plain") {
            dimension = "identity"
            applicationId = "com.lzzyha.rcam"
            versionNameSuffix = "-plain"
        }
        // Unverified alternate whitelist id, kept for future A/B tests.
        create("spoofeng") {
            dimension = "identity"
            applicationId = "com.iqoo.engineermode"
            versionNameSuffix = "-spoofeng"
        }
        // NOTE: test.com.vivo.yzz.cameratestforapi2 (also appType=17) was tried and
        // REJECTED by vivo's security guard: am start fails with "unknown error code 102"
        // even after pm enable. com.vivo.camera2pd above is the verified working id.
    }

    // Only the shipping identity is built by default. `assembleDebug` / `installDebug`
    // are aggregate tasks: without this guard they would also build AND install the
    // `plain` control build, whose 0.6x is black — a silent footgun on the device.
    // Opt in to the A/B identities explicitly:
    //     gradle :app:assemblePlainDebug -PclkAbFlavors=true
    androidComponents {
        beforeVariants(selector().withFlavor("identity" to "plain")) { it.enable = project.hasProperty("clkAbFlavors") }
        beforeVariants(selector().withFlavor("identity" to "spoofeng")) { it.enable = project.hasProperty("clkAbFlavors") }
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