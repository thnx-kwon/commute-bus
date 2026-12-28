plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// CI에서는 GITHUB_RUN_NUMBER가 빌드 번호 = 앱 버전 (인앱 업데이트 비교용)
val buildNo = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
val ksPass: String? = System.getenv("KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }

android {
    namespace = "com.kth.commutebus"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.kth.commutebus"
        minSdk = 29
        targetSdk = 34
        versionCode = buildNo
        versionName = "build-$buildNo"
    }
    buildFeatures { buildConfig = true }

    // 항상 같은 키로 서명해야 업데이트 설치가 됨 (키 파일 + 비밀번호는 GitHub Secret)
    signingConfigs {
        create("fixed") {
            storeFile = file("release.keystore")
            storePassword = ksPass
            keyAlias = "commutebus"
            keyPassword = ksPass
        }
    }
    buildTypes {
        debug { if (ksPass != null) signingConfig = signingConfigs.getByName("fixed") }
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    testImplementation("junit:junit:4.13.2")
}
