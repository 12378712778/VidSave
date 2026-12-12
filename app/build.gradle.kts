plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

/**
 * 模拟器联调开关。
 *
 * 正式发包（assembleRelease）永远只带 ARM 两个 ABI；只有本地跑 x86_64 模拟器时
 * 才用 `-Pvidsave.emu=true` 临时给 debug 构建放开 x86_64 —— 这样模拟器能装，
 * 而 release 包里绝不会混进 x86_64。
 */
val emuBuild = project.findProperty("vidsave.emu")?.toString() == "true"

android {
    namespace = "com.vidsave.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.vidsave.app"
        minSdk = 24
        targetSdk = 36
        versionCode = 75
        versionName = "4.4.4"

        // ABI 过滤下沉到各 buildType：release 固定 ARM，debug 才可能临时带 x86_64
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")

            // 铁律：正式包只允许 arm64-v8a / armeabi-v7a
            ndk {
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
        }

        debug {
            // 本地 x86_64 模拟器联调时才放开；平时与 release 保持同一组 ARM ABI
            ndk {
                abiFilters += if (emuBuild) {
                    listOf("x86_64", "arm64-v8a")
                } else {
                    listOf("arm64-v8a", "armeabi-v7a")
                }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests {
            // Robolectric 要读真实的 res / AndroidManifest
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += listOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt"
            )
        }
    }

    buildFeatures {
        viewBinding = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Media3 ExoPlayer：私密空间播放器（支持自定义 DataSource 流式解密 VSE2）
    implementation("androidx.media3:media3-exoplayer:1.5.1")

    implementation("androidx.biometric:biometric:1.1.0")

    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.17.2")

    // ---- L1：JVM 单测 ----
    testImplementation("junit:junit:4.13.2")
    // android.jar 里的 org.json 是空壳，单测要真实现
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")

    // ---- L3：androidTest ----
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.1")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test:core:1.6.1")
}
