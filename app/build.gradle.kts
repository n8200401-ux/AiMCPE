plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.chesslens"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.chesslens"
        minSdk = 26
        targetSdk = 34
        versionCode = 4
        versionName = "1.3"
    }
    signingConfigs {
        // Self-signed key kept in the repo so that every build can update a previously installed one.
        create("shared") {
            storeFile = file("chesslens.keystore")
            storePassword = "chesslens"
            keyAlias = "chesslens"
            keyPassword = "chesslens"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("shared")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    androidResources { noCompress += "wasm" }
    testOptions { unitTests.all { it.maxHeapSize = "2g"; it.systemProperties(System.getProperties().filter { (k, _) -> k.toString().startsWith("chesslens.") }.mapKeys { it.key.toString() }) } }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
