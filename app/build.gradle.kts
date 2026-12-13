plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// GitHub Actions の実行番号をバージョン番号に使う（ビルドごとに自動で増える）
val buildNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "com.ssrad814.nasphoto"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ssrad814.nasphoto"
        minSdk = 25
        targetSdk = 35
        versionCode = buildNumber
        versionName = "1.0.$buildNumber"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // 同じ中身から 2 種類の APK を作る
    //  standard   : これまでの版（Fire OS 6 以降の Fire TV・Fire タブレット）。設定・URL は今までどおり
    //  oldFireTv  : 古い Fire TV Stick（第2世代など、Fire OS 5 = Android 5.1）用
    flavorDimensions += "device"
    productFlavors {
        create("standard") {
            dimension = "device"
            isDefault = true
        }
        create("oldFireTv") {
            dimension = "device"
            minSdk = 22
            versionNameSuffix = "-old"
        }
    }

    // 署名鍵を固定 → 新しいビルドを「上書きインストール」でき、接続設定やサムネイルが消えない
    signingConfigs {
        create("fixed") {
            storeFile = file("signing.keystore")
            storePassword = "nasphoto"
            keyAlias = "nasphoto"
            keyPassword = "nasphoto"
        }
    }

    buildTypes {
        getByName("release") {
            // Fire TV Stick は非力なので、デバッグ版ではなく最適化されるリリース版を使う
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fixed")
        }
        getByName("debug") {
            signingConfig = signingConfigs.getByName("fixed")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/INDEX.LIST",
            )
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
}

dependencies {
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
    // NAS（Windows共有 / SMB）にアクセスするライブラリ。古いNAS向けにSMB1にも対応
    implementation("eu.agno3.jcifs:jcifs-ng:2.1.10")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
