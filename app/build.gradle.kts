import org.gradle.api.GradleException
import java.io.File
import java.util.Properties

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
 * 正式发包（assembleRelease）永远只带 arm64-v8a；只有本地跑 x86_64 模拟器时
 * 才用 `-Pvidsave.emu=true` 临时给 debug 构建放开 x86_64 —— 这样模拟器能装，
 * 而 release 包里绝不会混进 x86_64。
 */
val emuBuild = project.findProperty("vidsave.emu")?.toString() == "true"

/**
 * Release 签名配置：优先读取根目录 `keystore.properties`，其次读取环境变量
 * (`VS_STORE_FILE` / `VS_STORE_PASSWORD` / `VS_KEY_ALIAS` / `VS_KEY_PASSWORD`)；
 * 正式 Release 构建缺失签名配置时 fail-fast 报错，禁止静默回退 debug 签名。
 */
val keystoreProps = Properties().apply {
    val propsFile = rootProject.file("keystore.properties")
    if (propsFile.isFile) {
        propsFile.inputStream().use { load(it) }
    }
}

fun resolveSigningValue(propKey: String, envKey: String): String? =
    keystoreProps.getProperty(propKey)?.trim()?.takeIf { it.isNotEmpty() }
        ?: keystoreProps.getProperty(envKey)?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv(envKey)?.trim()?.takeIf { it.isNotEmpty() }

val releaseStoreFilePath = resolveSigningValue("storeFile", "VS_STORE_FILE")
val releaseStorePassword = resolveSigningValue("storePassword", "VS_STORE_PASSWORD")
val releaseKeyAlias = resolveSigningValue("keyAlias", "VS_KEY_ALIAS")
val releaseKeyPassword = resolveSigningValue("keyPassword", "VS_KEY_PASSWORD")
val releaseStoreFileObj = releaseStoreFilePath?.let { path ->
    val direct = file(path)
    if (direct.isFile) direct else rootProject.file(path).takeIf { it.isFile }
}
val hasReleaseSigning = releaseStoreFileObj != null &&
    !releaseStorePassword.isNullOrEmpty() &&
    !releaseKeyAlias.isNullOrEmpty() &&
    !releaseKeyPassword.isNullOrEmpty()

gradle.taskGraph.whenReady {
    // 仅在执行打包/签名/安装/发布类 Release 任务时强制要求正式签名，
    // 排除 lintRelease / lintVital* / compileRelease* / UnitTest / AndroidTest 等无需签名的校验与编译任务
    val signingTaskPrefixes = listOf(
        "assembleRelease",
        "bundleRelease",
        "packageRelease",
        "signRelease",
        "installRelease",
        "publishRelease"
    )
    val requiresReleaseSigning = allTasks.any { task ->
        task.project == project &&
            !task.name.contains("UnitTest", ignoreCase = true) &&
            !task.name.contains("AndroidTest", ignoreCase = true) &&
            signingTaskPrefixes.any { prefix -> task.name.startsWith(prefix) }
    }
    if (requiresReleaseSigning && !hasReleaseSigning) {
        throw GradleException(
            "Release 构建缺少正式签名配置：请在项目根目录提供 keystore.properties，" +
                "或配置完整环境变量 VS_STORE_FILE / VS_STORE_PASSWORD / VS_KEY_ALIAS / VS_KEY_PASSWORD" +
                "（已禁止静默回退 debug 签名）。"
        )
    }
}

val localProps = Properties().apply {
    val propsFile = rootProject.file("local.properties")
    if (propsFile.isFile) {
        propsFile.inputStream().use { load(it) }
    }
}

fun parseNdkVersionParts(name: String): List<Int> =
    Regex("\\d+").findAll(name).mapNotNull { it.value.toIntOrNull() }.toList()

fun compareNdkVersionLists(a: List<Int>, b: List<Int>): Int {
    val maxLen = maxOf(a.size, b.size)
    for (i in 0 until maxLen) {
        val va = a.getOrElse(i) { 0 }
        val vb = b.getOrElse(i) { 0 }
        if (va != vb) return va.compareTo(vb)
    }
    return 0
}

fun findLibCppInNdk(ndkRoot: File): File? {
    if (!ndkRoot.isDirectory) return null
    val prebuiltDir = File(ndkRoot, "toolchains/llvm/prebuilt")
    if (!prebuiltDir.isDirectory) return null
    val hostDirs = prebuiltDir.listFiles()
        ?.filter { it.isDirectory }
        ?.sortedBy { it.name }
        ?: return null
    for (hostDir in hostDirs) {
        val candidate = File(hostDir, "sysroot/usr/lib/aarch64-linux-android/libc++_shared.so")
        if (candidate.isFile) {
            return candidate
        }
    }
    return null
}

fun resolveNdkLibCppShared(): File? {
    val directNdkPaths = listOfNotNull(
        System.getenv("ANDROID_NDK_HOME")?.trim()?.takeIf { it.isNotEmpty() },
        System.getenv("ANDROID_NDK_ROOT")?.trim()?.takeIf { it.isNotEmpty() },
        localProps.getProperty("ndk.dir")?.trim()?.takeIf { it.isNotEmpty() }
    )
    for (ndkPath in directNdkPaths) {
        findLibCppInNdk(File(ndkPath))?.let { return it }
    }

    val sdkPaths = listOfNotNull(
        System.getenv("ANDROID_HOME")?.trim()?.takeIf { it.isNotEmpty() },
        System.getenv("ANDROID_SDK_ROOT")?.trim()?.takeIf { it.isNotEmpty() },
        localProps.getProperty("sdk.dir")?.trim()?.takeIf { it.isNotEmpty() }
    )
    for (sdkPath in sdkPaths) {
        val ndkBaseDir = File(sdkPath, "ndk")
        if (!ndkBaseDir.isDirectory) continue
        val versionDirs = ndkBaseDir.listFiles()
            ?.filter { it.isDirectory }
            ?.sortedWith { d1, d2 ->
                compareNdkVersionLists(
                    parseNdkVersionParts(d2.name),
                    parseNdkVersionParts(d1.name)
                )
            }
            ?: continue
        for (verDir in versionDirs) {
            findLibCppInNdk(verDir)?.let { return it }
        }
    }
    return null
}

val ndkJniLibsDir = layout.buildDirectory.dir("generated/ndkJniLibs")

android {
    namespace = "com.vidsave.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.vidsave.app"
        minSdk = 24
        targetSdk = 36
        versionCode = 107
        versionName = "4.6.15"

        // ABI 过滤下沉到各 buildType：release 固定 arm64-v8a，debug 才可能临时带 x86_64
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(ndkJniLibsDir)
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFileObj
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                null
            }

            // 铁律：正式包只允许 arm64-v8a（去掉 32 位 armeabi-v7a 瘦身）
            ndk {
                abiFilters += listOf("arm64-v8a")
            }
        }

        debug {
            // 本地 x86_64 模拟器联调时才放开；平时与 release 保持同一组 arm64-v8a
            ndk {
                abiFilters += if (emuBuild) {
                    listOf("x86_64", "arm64-v8a")
                } else {
                    listOf("arm64-v8a")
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
        buildConfig = true
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Media3 ExoPlayer：私密空间播放器（支持自定义 DataSource 流式解密 VSE2/VSE3）
    implementation("androidx.media3:media3-exoplayer:1.5.1")

    implementation("androidx.biometric:biometric:1.1.0")

    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")

    // ---- L1：JVM 单测 ----
    testImplementation("junit:junit:4.13.2")
    // android.jar 里的 org.json 是空壳，单测要真实现
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")

    // ---- L3：androidTest ----
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.1")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test:core:1.6.1")
}

val prepareNdkLibCppShared = tasks.register("prepareNdkLibCppShared") {
    val outputArm64Dir = ndkJniLibsDir.map { it.dir("arm64-v8a") }
    outputs.dir(outputArm64Dir)
    outputs.upToDateWhen { outputArm64Dir.get().asFile.resolve("libc++_shared.so").isFile }

    doLast {
        val libCppFile = resolveNdkLibCppShared()
        val isReleaseBuild = gradle.taskGraph.hasTask(":app:assembleRelease") ||
            gradle.taskGraph.hasTask("${project.path}:assembleRelease") ||
            gradle.taskGraph.allTasks.any { task ->
                task.project == project &&
                    task.name.contains("Release", ignoreCase = false) &&
                    ((task.name.startsWith("merge") && task.name.endsWith("JniLibFolders")) ||
                        task.name.startsWith("assembleRelease") ||
                        task.name.startsWith("bundleRelease") ||
                        task.name.startsWith("packageRelease"))
            }

        if (libCppFile == null) {
            if (isReleaseBuild) {
                throw GradleException(
                    "Release 构建缺少 arm64-v8a libc++_shared.so：未在 Android NDK 中找到 " +
                        "toolchains/llvm/prebuilt/*/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so。" +
                        "请配置 ANDROID_NDK_HOME / ANDROID_NDK_ROOT，或在 local.properties 中设置 ndk.dir，" +
                        "或在 ANDROID_HOME / ANDROID_SDK_ROOT / local.properties sdk.dir 下的 ndk/ 目录安装 NDK。"
                )
            } else {
                logger.warn(
                    "prepareNdkLibCppShared: 未找到 NDK 中的 aarch64-linux-android/libc++_shared.so，" +
                        "非 Release 构建跳过复制。"
                )
                return@doLast
            }
        }

        val targetDir = outputArm64Dir.get().asFile
        if (!targetDir.exists()) {
            targetDir.mkdirs()
        }
        val targetFile = File(targetDir, "libc++_shared.so")
        libCppFile.copyTo(targetFile, overwrite = true)
        logger.lifecycle("prepareNdkLibCppShared: 已复制 ${libCppFile.absolutePath} -> ${targetFile.absolutePath}")
    }
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach {
    dependsOn(prepareNdkLibCppShared)
}
