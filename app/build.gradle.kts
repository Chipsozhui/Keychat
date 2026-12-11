plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

android {
    namespace = "dev.keychat"
    compileSdk = 34
    defaultConfig {
        applicationId = "dev.keychat"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        // Публичные MQTT-брокеры (работают «из коробки», без своего сервера). Можно поменять в приложении.
        buildConfigField("String", "BROKERS",
            "\"wss://broker.emqx.io:8084/mqtt,wss://broker.hivemq.com:8884/mqtt,wss://test.mosquitto.org:8081/mqtt,wss://broker.connectmq.com:8084/mqtt\"")            
    }
    signingConfigs {
        create("keychat") {
            storeFile = file("keychat.jks"); storePassword = "keychat"; keyAlias = "keychat"; keyPassword = "keychat"
        }
    }
    buildTypes {
        getByName("release") { signingConfig = signingConfigs.getByName("keychat"); isMinifyEnabled = false }
        getByName("debug") { signingConfig = signingConfigs.getByName("keychat") }
    }
    buildFeatures { compose = true; buildConfig = true }
    composeOptions { kotlinCompilerExtensionVersion = "1.5.14" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.4")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt:coil-compose:2.6.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    implementation("com.goterl:lazysodium-android:5.1.0@aar")
    implementation("net.java.dev.jna:jna:5.14.0@aar")
    implementation("io.github.webrtc-sdk:android:125.6422.07")
}
