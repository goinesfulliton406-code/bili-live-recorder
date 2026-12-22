import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystorePropsFile = rootProject.file("signing/keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.isFile) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

// Opt in to Android framework tests without requiring a system image for ordinary offline builds.
val api31Tests = providers.gradleProperty("api31Tests").isPresent

android {
    if (api31Tests) sourceSets["test"].java.srcDir("src/api31Test/java")
    namespace = "com.mumaomeme.bilidanmaku"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    buildFeatures { buildConfig = true }

    defaultConfig {
        applicationId = "com.mumaomeme.bilidanmaku"
        minSdk = 26
        targetSdk = 35
        versionCode = 21
        versionName = "3.0.0"
    }

    signingConfigs {
        create("release") {
            val storeFilePath = keystoreProps.getProperty("storeFile")
            if (!storeFilePath.isNullOrBlank()) {
                storeFile = rootProject.file(storeFilePath)
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            if (keystorePropsFile.isFile) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
        }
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
        unitTests.isIncludeAndroidResources = api31Tests
        unitTests.all {
            if (api31Tests) {
                it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
                it.maxHeapSize = "2048m"
            }
            it.systemProperty("bili.live.smoke", System.getProperty("bili.live.smoke", "false"))
            it.systemProperty("bili.smoke.out", System.getProperty("bili.smoke.out", ""))
            val proxyHost = System.getProperty("https.proxyHost")
            val proxyPort = System.getProperty("https.proxyPort")
            if (!proxyHost.isNullOrBlank()) {
                it.systemProperty("https.proxyHost", proxyHost)
            }
            if (!proxyPort.isNullOrBlank()) {
                it.systemProperty("https.proxyPort", proxyPort)
            }
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.brotli:dec:0.1.2")
    implementation("com.google.zxing:core:3.5.3")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    if (api31Tests) testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
