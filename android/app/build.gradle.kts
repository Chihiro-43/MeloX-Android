import java.net.URI
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("androidx.baselineprofile")
}

fun String.asKotlinStringLiteral(): String = buildString {
    append('"')
    this@asKotlinStringLiteral.forEach { character ->
        when (character) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(character)
        }
    }
    append('"')
}

fun currentGitSha(): String {
    fun exec(vararg args: String): String = try {
        val process = ProcessBuilder(*args).redirectErrorStream(true).start()
        process.waitFor()
        process.inputStream.bufferedReader().readText().trim()
    } catch (_: Throwable) {
        ""
    }
    return listOf("git", "rev-parse", "HEAD").let { exec(*it.toTypedArray()) }
        .ifBlank { "" }
        .take(40)
}

// ───────────────────────────────────────────────────────────────────────────
// ONNX Runtime
//
// Upstream publishes no Android artifact on GitHub Releases (the release
// assets only cover Linux/macOS/Windows), so the Android runtime is fetched
// as a pinned archive whose SHA-256 is verified before it is used. The build
// can be pointed at a GitHub release asset:
//
//   ./gradlew :app:assembleRelease \
//     -PmeloxOnnxRuntimeUrl="https://github.com/<owner>/<repo>/releases/download/<tag>/<file>" \
//     -PmeloxOnnxRuntimeSha256="<sha256>"
//
// The Java classes come from the archive while the native libraries are
// staged separately, so the reduced runtime produced by
// `app/onnxruntime/build-onnxruntime.sh` can replace the upstream ones.
// ───────────────────────────────────────────────────────────────────────────
val onnxRuntimeVersion = "1.31.0"
val onnxRuntimeAarUrl: String = (project.findProperty("meloxOnnxRuntimeUrl") as String?)
    ?: "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/" +
        "$onnxRuntimeVersion/onnxruntime-android-$onnxRuntimeVersion.aar"
val onnxRuntimeAarSha256: String = (project.findProperty("meloxOnnxRuntimeSha256") as String?)
    ?: "72683787a80d0608a3121b967d8e1239aef48286826661c953211626690540a7"

val onnxRuntimeStageDir = layout.buildDirectory.dir("onnxruntime")
val onnxRuntimeClassesJar = onnxRuntimeStageDir.map { it.file("classes.jar") }
val onnxRuntimeJniLibsDir = layout.buildDirectory.dir("onnxruntime/jniLibs").get().asFile
val onnxRuntimeCacheDir = File(gradle.gradleUserHomeDir, "melox/onnxruntime")
val onnxRuntimePrebuiltDir = file("onnxruntime/prebuilt")

val downloadOnnxRuntime by tasks.registering {
    group = "build"
    description = "Downloads the ONNX Runtime Android archive and verifies its SHA-256."
    val url = onnxRuntimeAarUrl
    val sha256 = onnxRuntimeAarSha256
    val cacheDir = onnxRuntimeCacheDir
    val stageDir = onnxRuntimeStageDir
    val prebuilt = onnxRuntimePrebuiltDir
    inputs.property("url", url)
    inputs.property("sha256", sha256)
    // A locally built reduced runtime (app/onnxruntime/prebuilt/<abi>/*.so) may
    // appear after this task has already been cached. The file tree is
    // snapshotted when the task runs, so a new or replaced reduced library
    // invalidates the task and gets staged into the APK.
    inputs.files(fileTree(prebuilt) { include("**/*.so") })
    outputs.dir(stageDir)
    doLast {
        fun sha256Of(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        val archive = File(cacheDir, "onnxruntime-android-$onnxRuntimeVersion.aar")
        if (!archive.isFile || sha256Of(archive) != sha256) {
            cacheDir.mkdirs()
            val part = File(cacheDir, "${archive.name}.part")
            URI(url).toURL().openStream().use { input ->
                part.outputStream().use { output -> input.copyTo(output) }
            }
            val actual = sha256Of(part)
            if (actual != sha256) {
                part.delete()
                throw GradleException("ONNX Runtime checksum mismatch: expected $sha256 but got $actual")
            }
            if (!part.renameTo(archive)) {
                part.copyTo(archive, overwrite = true)
                part.delete()
            }
        }

        val stage = stageDir.get().asFile
        stage.deleteRecursively()
        stage.mkdirs()
        ZipFile(archive).use { zip ->
            val classes = zip.getEntry("classes.jar")
                ?: throw GradleException("ONNX Runtime archive does not contain classes.jar")
            zip.getInputStream(classes).use { input ->
                File(stage, "classes.jar").outputStream().use { output -> input.copyTo(output) }
            }
            for (abi in listOf("arm64-v8a", "armeabi-v7a")) {
                val target = File(stage, "jniLibs/$abi")
                target.mkdirs()
                for (name in listOf("libonnxruntime.so", "libonnxruntime4j_jni.so")) {
                    val entry = zip.getEntry("jni/$abi/$name") ?: continue
                    val reduced = File(prebuilt, "$abi/$name")
                    if (reduced.isFile) {
                        reduced.copyTo(File(target, name), overwrite = true)
                    } else {
                        zip.getInputStream(entry).use { input ->
                            File(target, name).outputStream().use { output -> input.copyTo(output) }
                        }
                    }
                }
            }
        }
    }
}

tasks.named("preBuild").configure { dependsOn(downloadOnnxRuntime) }

android {
    namespace = "com.lladlam.melox"
    compileSdk = 37
    // Glasmio 0.1.6 is compiled against Android 37.1; keep the runtime
    // target on 37 while compiling against the matching minor platform.
    compileSdkMinor = 1

    // ── 桌面应用名区分（2026-10-14）──────────────────────────────────────────
    // 三棵工作树产出的包名同属 com.lladlam.melox.android 系列、版本号也接近，
    // 同机共存时启动器里清一色「MeloX」，装的是哪一份完全分不出来。
    // ⚠ 为什么走 manifestPlaceholders 而不是覆写 @string/app_name：app_name 在
    //   values-zh-rCN / values-zh-rTW / values-ja 里被重复定义，只盖 default
    //   values/ 在中文（zh-CN）机器上不生效 —— 资源选择先看语言限定符。
    //   placeholder 在 manifest 合并期就地替换，与语言无关，单一事实来源。
    // ⚠ 版本号走 meloxVersionName 变量同时供 defaultConfig.versionName，
    //   以免升级版本时桌面名与实际版本脱节。
    // 🔴🔴 2026-11-23（用户：「去除应用名的 0.7.1」）：桌面名**不再带版本号**。
    //   label 基名 = 纯 "MeloX"（各变体追加 ·调试 / ·移植 / ·正式 后缀区分）。
    //   版本号仍由 defaultConfig.versionName（0.8.0）独立管理，升级不受影响。
    // 覆盖：-PmeloxAppLabel="……"。
    val meloxAppLabelBase: String =
        providers.gradleProperty("meloxAppLabel").orNull?.takeIf { it.isNotBlank() }
            ?: "MeloX"

    // OpenJTalk G2P frontend (Japanese AutoSync). Sources are vendored under
    // app/src/main/cpp/third_party/open_jtalk (Modified BSD).
    ndkVersion = "29.0.14206865"

    // Publish one APK per CPU architecture so a phone downloads only its own
    // native libraries instead of carrying both ONNX/FFmpeg copies.
    // 🔴 2026-11-13（用户明令）：只出 arm64-v8a，不再构建 armeabi-v7a。
    //   目标设备（iQOO 15 / vivo 车机）全是 64 位；去掉 32 位可省半个构建周期。
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a")
            isUniversalApk = false
        }
    }

    val buildRevision = providers.gradleProperty("meloxBuildRev").orElse("1").map { raw ->
        requireNotNull(raw.toIntOrNull()?.takeIf { it > 0 }) { "meloxBuildRev must be a positive integer" }
    }
    defaultConfig {
        buildConfigField("int", "BUILD_REV", buildRevision.get().toString())
        applicationId = "com.lladlam.melox.android"
        minSdk = 24
        targetSdk = 37
        // 2026-12-18：31 → 32。vivo/iQOO 的安装器对**同 versionCode** 的覆盖安装会
        // 回 "Success" 但实际不替换 base.apk（真机实测），必须递增才能装上。
        versionCode = 32
        versionName = "0.8.0"
        testInstrumentationRunner = providers.gradleProperty("meloxTestInstrumentationRunner")
            .getOrElse("com.lladlam.melox.core.autosync.AutoSyncDeviceRunner")
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
        buildConfigField(
            "String",
            "SPOTIFY_CLIENT_ID",
            providers.gradleProperty("meloxSpotifyClientId").orNull.orEmpty().asKotlinStringLiteral(),
        )
        buildConfigField(
            "String",
            "GIT_SHA",
            currentGitSha().asKotlinStringLiteral(),
        )
        // 方向锁总开关（默认 false = 锁竖屏，与 MeloX 主线一致）。
        // true 的变体（目前只有 debugPerf）会解除应用内横竖屏限制：
        //   · Manifest 的 MainActivity 不再写 portrait（改由 src/debugPerf/AndroidManifest.xml 覆盖）
        //   · MeloXApp 里那段「按播放页可见性切 SENSOR/PORTRAIT」的代码整个跳过
        // ⚠ 改这里会让 release/debug 跟着解锁 ⇒ 只允许在 buildType 里覆写，不要动这一行。
        buildConfigField("boolean", "UNLOCK_ORIENTATION", "false")
        // 上游 0.8.0 的 MeloXVersion.rev 读 BuildConfig.BUILD_REV，但上游 build.gradle
        // 漏了定义；这里补上（发布 tag 用 0.8.0-vN，可用 -PmeloxBuildRev 覆盖）。
        buildConfigField("int", "BUILD_REV", (providers.gradleProperty("meloxBuildRev").orNull ?: "31"))
        // 帧级取证探针（`MeloXFrameTrace`）。默认关闭；只有 debugPerf 打开。
        // ⚠ 提 PR 前与 `core/diag/MeloXFrameTrace.kt` 一起删除。
        buildConfigField("boolean", "FRAME_TRACE", "false")
        buildConfigField("boolean", "PERF_OVERLAY", "false")
        // 🔇 测试专用静音变体（2026-11-30）：`-PmeloxForceMute=true` 时，
        //   `MeloXCastAudioProcessor` 在 PCM 层把样本抹零 ⇒ 无论音量条/ducking/误触怎么变，
        //   都不会外放。默认 false，正常构建逐字节不受影响（R8 会把常量分支折掉）。
        buildConfigField(
            "boolean",
            "FORCE_MUTE",
            if ((providers.gradleProperty("meloxForceMute").orNull ?: "false").equals("true", true)) {
                "true"
            } else {
                "false"
            },
        )
    }

    androidResources {
        // Keep only the locales declared in res/xml/locales_config.xml. AndroidX
        // and Material ship dozens of unused translations; filtering them trims
        // resources.arsc and the per-locale configuration set.
        localeFilters += listOf("en", "zh-rCN", "zh-rTW", "ja", "tr")
    }

    // ── Release signing ─────────────────────────────────────────────────────
    // Resolution order (first hit wins) for each value:
    //   1. -PmeloxRelease*  or  $GRADLE_USER_HOME/gradle.properties
    //   2. android/keystore.properties   (in-repo; copy keystore/ to build machines)
    //
    // Every release APK must be signed by exactly one certificate:
    //   CN=MeloX, OU=Development, O=lladlam, C=CN
    //   SHA-256 dfcca9865b87a402d341985a48eb132bd8679dfa6d9d502f365dd16210a5ebe9
    // Android refuses to *update* an installed app whose new APK carries a
    // different key (INSTALL_FAILED_UPDATE_INCOMPATIBLE). Mixing a throwaway
    // debug key with a real release key — as this project used to — makes every
    // install fail until the old package is uninstalled. Never swap this key.
    val meloxKeystoreProperties = rootProject.file("keystore.properties")
        .takeIf { it.isFile }
        ?.let { file -> Properties().apply { file.inputStream().use { load(it) } } }

    fun meloxSigningValue(key: String): String? =
        providers.gradleProperty(key).orNull?.takeIf { it.isNotBlank() }
            ?: meloxKeystoreProperties?.getProperty(key)?.takeIf { it.isNotBlank() }

    val keystorePath = meloxSigningValue("meloxReleaseStoreFile")
    val keystorePassword = meloxSigningValue("meloxReleaseStorePassword")
    val keyAliasValue = meloxSigningValue("meloxReleaseKeyAlias")
    val keyPasswordValue = meloxSigningValue("meloxReleaseKeyPassword")
    val meloxReleaseSigning = if (
        keystorePath != null && keystorePassword != null && keyAliasValue != null && keyPasswordValue != null
    ) {
        signingConfigs.create("meloxRelease") {
            storeFile = rootProject.file(keystorePath)
            storePassword = keystorePassword
            keyAlias = keyAliasValue
            keyPassword = keyPasswordValue
            // minSdk is 24, so every device this app can run on understands APK
            // Signature Scheme v2 (introduced in Android 7.0) — AGP therefore
            // never emits a v1 (JAR) signature and silently ignores
            // enableV1Signing. Spell out v2 + v3 explicitly anyway: v3 is what a
            // hand-signed APK would carry and it keeps key rotation possible. v4
            // (fs-verity) stays off — it needs a matching .idsig and buys
            // nothing for adb installs.
            enableV2Signing = true
            enableV3Signing = true
            enableV4Signing = false
        }
    } else null

    buildTypes {
        getByName("debug") {
            // 默认使用 .dev 包名，保证调试包能与商店版共存（本地 git 历史详见
            // LOCAL-CUSTOMIZATION.md；manifest 的 authorities 全是 ${applicationId}.xxx
            // 模板，换 id 自动错开，无需额外改动）。
            // 真机覆盖测试需要同一包名时，用
            //   ./gradlew :app:assembleDebug -PmeloxDebugSamePackage=true
            // 让 debug 变体复用 release 包名与 release 签名，可直接覆盖安装，数据不会丢。
            val samePackageAsRelease = providers.gradleProperty("meloxDebugSamePackage")
                .orNull?.toBoolean() == true
            if (samePackageAsRelease) {
                applicationIdSuffix = ""
                meloxReleaseSigning?.let { signingConfig = it }
            } else {
                applicationIdSuffix = providers.gradleProperty("meloxDebugApplicationIdSuffix").getOrElse(".dev")
            }
            // 本地保留：appLabel 桌面名定制（见 LOCAL-CUSTOMIZATION.md §二）。
            // ★ label 后缀抽成属性：默认仍「·调试」（主树行为逐字不变），临时验证包可在
            //   构建时用 -PmeloxDebugLabelSuffix=·xxx 覆盖成独立名字，与正式包一眼区分。
            val debugLabelSuffix =
                providers.gradleProperty("meloxDebugLabelSuffix").getOrElse("·调试")
            manifestPlaceholders["appLabel"] = "$meloxAppLabelBase$debugLabelSuffix"
        }

        // ── debugPerf：不卡的 debug ──────────────────────────────────────────
        // 名字带 debug 前缀：它本质是 debug 变体的优化版，不是第三种发布形态。
        // 用户实测「debug 明显比 release 卡」。原因不是代码，是变体配置：
        //   ① debuggable=true ⇒ ART 关闭 JIT/AOT 与 profile-guided 优化，全程走
        //      解释器友好但慢的路径。Compose 全是小方法，受影响最大。
        //   ② debug 没有 R8 ⇒ 无内联、无死代码消除、保留全部 Compose 诊断开销。
        // release 两条都占了，所以流畅。
        // debugPerf 把这两条都打开，同时沿用 debug 的包名与 debug key ⇒ 可以直接
        // 覆盖安装替换掉卡顿的 debug 包，不用卸载、不丢数据。
        //   构建：./gradlew :app:assembleDebugPerf --offline --no-daemon
        //   装机：adb install -r app/build/outputs/apk/debugPerf/app-debugPerf.apk
        // 桌面应用名：由本文件 buildTypes 里的 manifestPlaceholders["appLabel"]
        // 注入（「MeloX <版本>·调试 / ·性能 / ·正式」，2026-10-14）。

        // ⚠ AGP sourceSet 不随 initWith 继承，目录名就是 buildType 名。
        create("debugPerf") {
            initWith(getByName("debug"))
            // ★ 2026-10-31 对比实测：本地性能版与移植版同源，需同机共存对比。
            //   移植版(_pr-final) 保持 .dev；本版(rebuild) 用 .dev.local 区分，避免互相覆盖数据。
            // ★ 2026-11-10 port/glasmio：后缀抽成属性，移植分支用 `.glasmio` 与主树同机共存。
            //   默认值仍是 `.dev.local` ⇒ 主树 rebuild 分支行为**逐字不变**。
            //   ⚠ 合并回主树前必须删掉 android/gradle.properties 里的
            //     `meloxDebugPerfSuffix=.glasmio` 那一行，否则主树包名被带走。
            applicationIdSuffix = providers.gradleProperty("meloxDebugPerfSuffix").getOrElse(".dev.local")
            // ★ 2026-10-30 用户口径：**默认沿用 Android debug 证书**，保证能覆盖安装设备上现有的调试包；
            //   需要与 release 同签名（可互相覆盖 release 包）时，构建时加 -PmeloxDebugPerfSigning=local。
            val debugPerfUseLocalSigning = providers.gradleProperty("meloxDebugPerfSigning")
                .orNull?.equals("local", ignoreCase = true) ?: false
            if (debugPerfUseLocalSigning) meloxReleaseSigning?.let { signingConfig = it }
            // 桌面名：主树是「·本地·性能」，移植分支用「·移植」区分（2026-11-10）。
            // ⚠ 与包名后缀 meloxDebugPerfSuffix 同源于分支用途，合并回主树时一并回退。
            val debugPerfLabelSuffix =
                providers.gradleProperty("meloxDebugPerfLabelSuffix").getOrElse("·本地·性能")
            manifestPlaceholders["appLabel"] = "$meloxAppLabelBase$debugPerfLabelSuffix"
            // ── 解除横竖屏限制（2026-10-08 用户要求，仅此一版）────────────────
            // 对齐 MeloX 原版：不锁竖屏，方向完全交给系统 / 传感器。
            // 生效的两处：① src/debugPerf/AndroidManifest.xml 把 MainActivity 的
            // screenOrientation 从 portrait 改成 unspecified
            //            ② MeloXApp.kt 跳过运行时 SENSOR/PORTRAIT 强制切换
            // ⛔ 不要把这一行挪到 debug / release —— 只这一版解锁。
            buildConfigField("boolean", "UNLOCK_ORIENTATION", "true")
            // ★ 2026-11-09：帧级取证常开（`MeloXFrameTrace`）。
            //   动机：真机不在手边时无法用 gfxinfo / atrace，且注入点击 ≠ 真手指。
            //   打开后每次「播放页开/合」落盘一份 CSV 到 Downloads/MeloXTrace/。
            //   ⚠ 这是本地取证专用，⛔ 不进 PR；release/debug 保持 false。
            buildConfigField("boolean", "FRAME_TRACE", "true")
            buildConfigField("boolean", "PERF_OVERLAY", "true")
            // ⚠ 核心开关：ART 恢复优化 + 手写 Baseline Profile 才会被真正用于 AOT。
            // ★ 2026-10-24：正式恢复本变体的设计用途 ——「性能同 release，且仍能抓日志」。
            //   isDebuggable = false ⇒ ART 恢复 AOT / JIT 与 profile-guided 优化（release 同级流畅度）；
            //   isMinifyEnabled = true ⇒ R8 内联 / 死代码消除 / 去掉 Compose 诊断开销。
            //   日志不丢靠 proguard 规则，见下方 proguardFiles 与 proguard-rules.pro 顶部注释。
            isDebuggable = false
            // 🔴🔴 2026-11-21 晚（用户报「歌名/控件位置在跳、偶尔卡住」）：
            //   **真正根因在构建变体，不在动画代码**。逐帧取证（MXC/MXS 探针）显示
            //   转场期帧间隔出现 334ms / 409ms / 427ms / 585ms / 989ms / 1280ms /
            //   1357ms / 1665ms 的**大空洞**（正常 16ms）⇒ 画面几帧不刷新后一次性
            //   跳过去 = 肉眼「位置在跳」。空洞期间伴随 `Compiler allocated 4~9MB`
            //   （JIT 现场编译）与 `AGSL flowing-light shader ready`。
            //   原因：2026-11-16 为「编译太慢」把 R8 关掉（`isMinifyEnabled=false`）⇒
            //   无内联 / 无死代码消除 / Compose 诊断开销全留 ⇒ AOT 覆盖不足、JIT 补编。
            //   ⇒ 恢复 true（与本变体「性能同 release」的原设计一致）。
            //   ⚠ 代价：全量构建 ~4min（增量仍在 1~2min）。提 PR 前本就是 true。
            isMinifyEnabled = true
            // :baselineprofile（com.android.test）只暴露 dev / release 两种变体，
            // 新增的 debugPerf 必须声明回退，否则 baselineProfile 依赖解析直接失败。
            matchingFallbacks += listOf("dev", "debug")
            // ⚠ 用 optimize 默认文件（AGP 9.x 已禁用 `proguard-android.txt`：它含
            //   `-dontoptimize`，会让 R8 跳过大量优化）。该文件内含
            //   `-assumenosideeffects class android.util.Log`，会把 Log 的 v/d/i/w/e 调用
            //   当无副作用**整条删除**（release dex 里 util/Log 引用为 0，dexdump 实证）⇒
            //   minify 之后一条日志都不剩，这正是「正式版抓不到日志」的真因（不是 ROM）。
            //   破解办法见 proguard-rules.pro 顶部：用 `-keep` 钉住 android.util.Log，
            //   R8 不会对被 keep 的方法应用无副作用假设 ⇒ 日志保留、优化不降级。
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }

        getByName("release") {
            manifestPlaceholders["appLabel"] = "$meloxAppLabelBase·正式"
            meloxReleaseSigning?.let { signingConfig = it }

            // ── Package id ──────────────────────────────────────────────────
            // Published releases MUST keep com.lladlam.melox.android: previous
            // MeloX Android releases (0.6.5 and earlier) use that id and the same
            // MeloX signing certificate, so a suffix would install a second app
            // and existing users would never receive the update.
            // For a side-by-side test build pass
            // -PmeloxReleaseIdSuffix=.fork explicitly.
            val releaseIdSuffix = providers.gradleProperty("meloxReleaseIdSuffix").orNull.orEmpty()
            if (releaseIdSuffix.isNotBlank()) {
                applicationIdSuffix = releaseIdSuffix
            }

            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            // 🔴 2026-12-09 R130：**保持 3.22.1，不要升到 3.31.6**。
            //   wt-ui-player 带进来的 3.31.6「修 Clang 21 不识别」在本机不成立：实测两版
            //   都能打印 `The CXX compiler identification is Clang 21.0.0`，随后同样
            //   **SIGSEGV (rc=139)** 死在 `Detecting C compiler ABI info` —— 那是本机
            //   火绒 HIPS 注入 cmake 进程的环境问题（见 `build_floating.ps1` 的同类绕行），
            //   与 cmake 版本无关。主树 12-06 用 3.22.1 + NDK 29 **构建成功过**（产物在
            //   `app/build/intermediates/cxx/Debug/29r4t572/`），升版本只会让主树的 `.cxx`
            //   缓存失配、触发重新 configure ⇒ 把主树也拖进段错误。出包验证见 R130 记录。
            version = "3.22.1"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        resources.excludes += "/google/protobuf/**"

        // Build-time profile source. ART consumes the compiled
        // assets/dexopt/baseline.prof; shipping the 1.3 MB text copy only
        // bloats the APK.
        resources.excludes += "/baseline-prof.txt"

        // ── 包体压缩（2026-10-18 用户要求「减少包体体积」，且**只压缩、不去除**）──
        // 现代 AGP 默认把 .so 以 **stored（不压缩）** 方式塞进 APK（`extractNativeLibs=false`，
        // 直接 mmap 加载，启动快）。代价是 APK 里 61MB 的 native 库一个字节都不省 ——
        // 它们本来就是可压缩的 ELF（实测 libonnxruntime.so 压缩率 ~50%）。
        // 打开 legacy packaging 后它们走 deflate 进包，APK 体积明显下降；
        // 代价是安装时要把 .so 解压到 /data/app（安装体积变大、首次启动略慢），
        // 以及 AndroidManifest 的 `android:extractNativeLibs` 会被置为 true。
        // ⚠ 这是"压缩"不是"去除"：arm64-v8a 的 native 库完整保留（2026-11-13 起只构建 arm64）。
        jniLibs {
            useLegacyPackaging = true
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // The bottom-chrome animation runs a per-frame Compose semantics diff
    // whenever a third-party accessibility service is bound. Device-driven
    // BaselineProfileGenerator is unusable on the target vivo (instrumentation
    // crashes, logcat blocked), so a hand-authored profile covering the
    // animation / recomposition / semantics / glass-shader hot path is
    // shipped instead. Regenerate with `tmp/gen_baseline_profile.py`.
    baselineProfile {
        saveInSrc = true
    }

    // Feed the authored profile into every variant that ships to a device.
    sourceSets {
        getByName("main") {
            resources.directories.add("src/main/baselineProfiles")
            // Translations live outside `res/` so a contributor can add one folder
            // per language without touching code or the default strings.
            // See `android/app/i18n/README.md`.
            res.directories.add("i18n")
            // ONNX Runtime native libraries, staged by the `downloadOnnxRuntime`
            // task (see the ONNX Runtime block at the top of this script).
            jniLibs.directories.add(onnxRuntimeJniLibsDir.absolutePath)
        }
    }

    // ── Never emit an unsigned release APK ──────────────────────────────────
    // Without a signing config AGP still reports success and writes
    // `app-release-unsigned.apk`, which can never be installed on any device.
    // That silent downgrade is exactly what made release installs fail.
    // Fail loudly and early instead, with instructions on how to supply the key.
    val meloxSigningHint = """
        Release build requested but no signing material is available.
        Provide one of the following:
          - android/keystore.properties (copy it plus the keystore/ directory to this machine)
          - -PmeloxReleaseStoreFile=... -PmeloxReleaseStorePassword=... -PmeloxReleaseKeyAlias=... -PmeloxReleaseKeyPassword=...
          - the same four keys in ${'$'}GRADLE_USER_HOME/gradle.properties
        Refusing to build an unsigned release APK.
    """.trimIndent()

    val meloxReleaseTaskRequested = gradle.startParameter.taskNames.any { task ->
        val name = task.substringAfterLast(':').lowercase()
        name.contains("release") || name == "build" || name == "bundle" ||
            name == "install" || name == "publish"
    }

    if (meloxReleaseSigning == null && meloxReleaseTaskRequested) {
        throw GradleException(meloxSigningHint)
    }

    // Belt and braces: the configure-time check above is skipped by tooling that
    // does not populate startParameter (notably IDE sync). Anchor a guard on the
    // release packaging tasks themselves.
    tasks.matching {
        it.name == "preReleaseBuild" || it.name == "assembleRelease" ||
            it.name == "bundleRelease" || it.name == "packageRelease"
    }.configureEach {
        doFirst {
            if (meloxReleaseSigning == null) throw GradleException(meloxSigningHint)
        }
    }
}

// 🔴 2026-12-06：Compose 稳定性声明（见 `android/compose_stability.conf` 顶部说明）。
//   目的：让 `MeloXIOSNowPlayingSharedHost` 的参数被判定为稳定 ⇒ 参数不变时可跳过
//   ⇒ 展开/收起动画期不再每帧重跑 1278 行函数体（实测 anim 3~5ms/帧 → 目标 <1ms）。
composeCompiler {
    // Kotlin 2.4 起单数 API 是 ERROR 级弃用 ⇒ 改用复数版（ListProperty<RegularFile>）。
    stabilityConfigurationFiles.add(rootProject.layout.projectDirectory.file("compose_stability.conf"))
}

kotlin {
        compilerOptions {
            optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
        }
    }

dependencies {
    implementation("xyz.gianlu.librespot:librespot-lib:1.6.5")
    implementation(project(":innertube"))
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")

    // Optional official Apple MusicKit for Android AARs. Download them from
    // Apple Developer and place only these two files in app/libs/:
    // musickitauth-release-*.aar and mediaplayback-release-*.aar.
    // The app remains catalog-capable when the optional files are absent.
    implementation(fileTree("libs") {
        include("musickitauth-release-*.aar", "mediaplayback-release-*.aar")
    })

    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)

    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    // 🔴 2026-11-25：glasmio v0.1.4 的 GlasmioIcons.kt 把部分 SfSymbol 映射到
    //   Icons.Filled.Pause 等 **extended** 图标；melox 原先只有 core ⇒ 切到暂停态时
    //   运行期 NoClassDefFoundError: androidx.compose.material.icons.filled.PauseKt。
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.navigation:navigation-compose:2.9.8")

    // Kyant0/AndroidLiquidGlass (Backdrop). The high-level MeloX controls in
    // ui/glass are adapted from the project's official LiquidButton and
    // LiquidBottomTabs examples while preserving MeloX's iOS geometry.
    implementation("io.github.kyant0:backdrop:2.0.0")
    implementation("io.github.kyant0:shapes:1.2.0")
    implementation("io.github.kyant0:capsule:2.1.3")

    // Glasmio liquid-glass menus. The AAR declares minSdk 31; the manifest
    // override keeps Android 7-11 installable, where MeloX uses its own
    // dropdown implementation instead of composing Glasmio menus.
    // 上游改走 Maven；本分支 vendored 本地 AAR（含 fork 补丁）⇒ 不能同时引，否则 so 重复。
    // Sonify PageGradient / TrackBackdropGradient quantizer (material-color-utilities
    // Java port used by the upstream Sonify project). GPL-3.0-compatible dependency.
    implementation("me.tatarka.google.material:material-color-utilities:0.1.2")

    // Glasmio（Apache-2.0）：iOS 27 Liquid Glass 的 1:1 复刻渲染层，供 port/glasmio
    // 分支做材质对照。它本身是从 kyant0 backdrop 分支出来的，光学更完整
    // （face 矩阵 + mip 金字塔 + CASDF 场）。⚠ 若与 MeloX 的 Kotlin 2.3.21 /
    // Compose BOM 2026.06 不兼容（元数据版本或 1.12 API），改走「复制源码」路线。
    // ★ 版本沿革：0.1.2 → 0.1.3（2026-11-12，纯性能/稳定性更新，复用编译玻璃程序、
    //   减少 detached backdrop 工作、稳定 adaptive toolbar/sidebar/floating-search
    //   过渡，无 API 变更）→ 0.1.4（2026-11-25，本地 AAR 重打）
    //   → **0.1.6（2026-12-11，与上游 b6ecc874 同版）**。
    //   0.1.4 = GlasmioIcons 把部分 SfSymbol 映射到 extended 图标（见上方依赖）；
    //   其 API 供 meilox BottomSheet 三槽接线使用（two-rate 光学阶段降级为 null）。
    // 🔴 2026-12-11 glasmio 0.1.6 升级（源码树 D:/OH-workspace/GlasmioBuild-016）：
    //   · core/glass 本就在 0.1.6 基线（glass 另有 fork 补丁，见下一条注释）；
    //   · **ui 模块 0.1.3→0.1.6**：24 个文件取上游新版、补 6 个新文件（锚定呈现 /
    //     级联菜单 / 横向滚动条 / 面板动效），`IosMenus.kt` 直接采用上游 0.1.6
    //     （旧 fork 的 morph 交接补丁暂时移除，需真机复测收起是否闪）；
    //   · `GlassBottomBar.kt` **保留 fork 参数**（expandedHeight / placeholderItem /
    //     onCompactPlaceholderClick / trailingPanel），只做 0.1.6 动效 API 适配：
    //     `selectionMotion.modifier` → `gestureModifier(highlight)`、
    //     `onDragStopped(position)` → `(position, isTap)`；
    //   · icons 仍为 classes-only 本地 AAR（**不带**上游 74MB `assets/glasmio/sfcompose`
    //     .sfc 资产），APK 体积不变；若将来要用 SFCompose 渲染再单独接资产。
    // ★ glasmio-glass 为**本地源码构建**的 aar（单点补丁）。
    //   源码树 D:/OH-workspace/GlasmioBuild ≈ v0.1.3 + 一处修复：
    //   render/DrawBackdropModifier.kt 的「native 材质尚未完成」分支原本不裁剪，
    //   而玻璃主体是矩形 SDF ⇒ 菜单展开首帧在圆角外露出一块亮矩形。已补
    //   withForegroundClip（与已完成分支一致）。
    //   字节码级自证：DrawBackdropNode 的 createOutline 3→4、clipPath 6→8。
    // ⚠ files() 不传递依赖 ⇒ 下面显式补回，保持与走 Maven 时相同的解析结果：
    // glasmio-core / glasmio-icons / kyant0-shapes 1.2.1 / reorderable。
    // 🔴🔴 2026-11-13：**glasmio-core / icons 也切本地 AAR**。
    //   用 Maven 时它们的 pom 里 `import compose-bom 2026.09.00`，会把整个 Compose
    //   抬到 1.12.1（dependencyInsight 实证：animation-core 1.12.1 ← glasmio-core 的
    //   BOM 传递）。真机日志实证 1.12.1 的 `SeekableTransitionState` 在动画完成态把
    //   fraction 重置回 0 ⇒ 播放页背景「停留后归位」+「退出跳过缩放」，rebuild 分支
    //   （1.11.3）正常。⇒ 四个 glasmio 模块全部切本地 AAR ⇒ Compose 回到 1.11.3。
    // 🔴🔴 2026-12-15 glasmio 组件按**最新 release** 重打（tag v0.1.6 / 611819e
    //   "chore(release): prepare Glasmio 0.1.6"，2026-12-03）。
    //   ⛔ 上一版（0.1.7-melox）是照上游 main 打的，main 上带 `prerelease` 标签
    //      （c0c1950）＝开发中构建，不是 release；已弃用，不再进包。
    //   ★ 与 0.1.6-melox 的区别（源码树 GlasmioBuild-016 对照 tag v0.1.6 逐文件核过）：
    //      · glasmio-core：与 release **逐字节相同**，无补丁；
    //      · glasmio-ui  ：唯一差异是 `GlassBottomBar.kt`（本仓统一底栏 + 尾部迷你面板）；
    //      · glasmio-glass：10 个文件带 fork 补丁（mip 金字塔 / 渐进模糊 / 场渲染 /
    //        菜单形变 / 背景裁剪），这一版**全部回到 release 原样**，先验真机闪烁是否来自补丁；
    //      · glasmio-icons：release 原样（`SfIcon` 仍走字体字形 + Material 回退，
    //        不依赖 `io.github.nevodev:sfcompose`），74MB `assets/glasmio/sfcompose`
    //        已剥掉（255KB），APK 体积不变。
    // ⚠ files() 不传递依赖 ⇒ 下面显式补回，保持与走 Maven 时相同的解析结果：
    // glasmio-core / glasmio-icons / kyant0-shapes 1.2.1 / reorderable。
    // 🔴🔴 2026-11-13：**glasmio-core / icons 也切本地 AAR**。
    //   用 Maven 时它们的 pom 里 `import compose-bom 2026.09.00`，会把整个 Compose
    //   抬到 1.12.1（dependencyInsight 实证：animation-core 1.12.1 ← glasmio-core 的
    //   BOM 传递）。真机日志实证 1.12.1 的 `SeekableTransitionState` 在动画完成态把
    //   fraction 重置回 0 ⇒ 播放页背景「停留后归位」+「退出跳过缩放」，rebuild 分支
    //   （1.11.3）正常。⇒ 四个 glasmio 模块全部切本地 AAR ⇒ Compose 回到 1.11.3。
    // 🔴 2026-12-18：glasmio glass/core/ui 升级到 tag v0.1.7（43e47b5，2026-12-16 release）。
    //   · core/glass：release 原样；ui：仅保留 MeloX fork 的 GlassBottomBar 统一底栏+尾部迷你面板
    //     参数（三方合并到 v0.1.7，补回 v0.1.7 新增的 GlasmioNavigationBarStyle 枚举）。
    //   · icons 继续用 0.1.6-melox（不参与玻璃渲染；v0.1.7 的 sfcompose 路径会 NoClassDefFoundError）。
    //   · 旧 aar（0.1.6-release）备份在 .workbuddy/tmp/aar-backup-018/。
    implementation(files("libs/glasmio-glass-0.1.7-release.aar"))
    implementation(files("libs/glasmio-ui-0.1.7-release.aar"))
    implementation(files("libs/glasmio-core-0.1.7-release.aar"))
    // ⚠ icons **继续用 0.1.6-melox（fork 版）**，不用 release 原版：
    //   tag v0.1.6 的 `SfIcon` 在字体字形缺失时会走 `SfComposeIcon.rememberSfComposeGlyph`
    //   ⇒ 引用 `com.nevoit.sfcompose.symbols.SymbolScale`，而本仓没接
    //   `io.github.nevodev:sfcompose`（它带 74MB 资产且会把 Compose 抬到 1.12.x）
    //   ⇒ 真机 `NoClassDefFoundError` 闪退（两次实测，堆栈都落在 SfComposeIcon.kt:54）。
    //   fork 版 icons 已把这条 sfcompose 路径摘掉（只留字体字形 + Material 回退），
    //   图标不参与玻璃渲染 ⇒ 与 release 的视觉/行为一致。
    implementation(files("libs/glasmio-icons-0.1.6-melox.aar"))
    implementation("io.github.kyant0:shapes:1.2.1")
    implementation("sh.calvin.reorderable:reorderable:3.1.0")

    implementation("androidx.media3:media3-common:1.10.1")
    implementation("androidx.media3:media3-datasource:1.10.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.10.1")
    implementation("androidx.media3:media3-exoplayer:1.10.1")
    implementation("androidx.media3:media3-session:1.10.1")
    // Prebuilt Media3 FFmpeg audio decoder by Jellyfin (GPL-3.0); software FLAC fallback
    // for devices whose platform FLAC decoder is broken (QtiFlacDecoderWorkaround).
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")

    // AutoSync word-level lyric alignment. Inference is fully local (ONNX
    // Runtime on CPU); weights are supplied per language, never bundled here.
    // The runtime archive is fetched and checksum-verified by the
    // `downloadOnnxRuntime` task instead of being resolved as a Maven artifact.
    implementation(files(onnxRuntimeClassesJar).builtBy(downloadOnnxRuntime))

    implementation("io.coil-kt.coil3:coil-compose:3.5.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.5.0")
    implementation("com.squareup.okhttp3:okhttp:5.3.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:5.3.0")
    // LX Music-compatible user source scripts run in an isolated QuickJS context.
    implementation("wang.harlon.quickjs:wrapper-android:3.2.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.google.zxing:core:3.5.4")

    // External lyric integrations.
    implementation("io.github.proify.lyricon:provider:0.1.70")
    implementation("com.github.HChenX:SuperLyricApi:3.4")
    // HyperOS Focus / Super Island notification payload builder.
    implementation("com.xzakota.hyper.notification:focus-api:1.4")
    // Optional non-root HyperOS compatibility path. If Shizuku is unavailable or
    // permission is denied, MeloX continues publishing Focus notifications directly.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")
    // bzip2 decoder for the BSDIFF40 incremental-update patches.
    implementation("org.apache.commons:commons-compress:1.27.1")
    // Framework Binder signatures used only at compile time. Android supplies the
    // real hidden interfaces at runtime; this module is never packaged in the APK.
    compileOnly(project(":hidden-api"))

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // ★ 2026-11-25（meilox 1:1 移植自验证）：官方 PlayerSheetMotionTest 需要
    //   runTest / advanceTimeBy / runCurrent（sheet 状态机的虚拟帧时钟）。
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    // 单测里要用 dp/Rect 等 Compose 类型做纯几何断言（不需要 Android runtime）。
    testImplementation(platform("androidx.compose:compose-bom:2026.06.00"))
    testImplementation("androidx.compose.runtime:runtime")
    testImplementation("androidx.compose.ui:ui-geometry")
    testImplementation("androidx.compose.ui:ui-unit")

    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    baselineProfile(project(":baselineprofile"))
}
