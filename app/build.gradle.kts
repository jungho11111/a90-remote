plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jjanggyu.a90remote"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.jjanggyu.a90remote"
        minSdk = 26
        targetSdk = 34
        versionCode = 10
        versionName = "3.7"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("org.java-websocket:Java-WebSocket:1.5.6") {
        // 안드로이드에서는 slf4j 로그를 쓰지 않으므로 api를 빼고 nop 바인딩만 넣는다
        exclude(group = "org.slf4j", module = "slf4j-api")
    }
    implementation("org.slf4j:slf4j-nop:1.7.36")
    // 한글 글자 인식(퀘스트·팝업 자동 클릭). 모델이 APK에 포함되는 bundle 버전.
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
}
