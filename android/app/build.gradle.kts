plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
// TVBox Python sites need the embedded interpreter (wheels are fetched at build time): opt in with -Pidj.python=true.
val withPython = providers.gradleProperty("idj.python").orNull == "true"
if (withPython) apply(plugin = "com.chaquo.python")
// Android 5.0 (API 21): every bundled library and native .so declares minSdk 21 or lower.
val MIN_SDK_VERSION = 21

android {
    // Local color-bar fixture is Debug-only; no sample media is added to a Release artifact.
    sourceSets.getByName("debug").assets.srcDir("../../STVTests/Fixtures")
    sourceSets.getByName("debug").assets.srcDir("../../examples/plugins")
    // Exact user collection supplied locally for native QA, never bundled in a release APK.
    sourceSets.getByName("androidTest").assets.srcDir(layout.buildDirectory.dir("generated/novel-qa-assets"))
    sourceSets.getByName("androidTest").assets.srcDir("../../STVTests/Fixtures")
    sourceSets.getByName("androidTest").assets.srcDir("../../examples/plugins/rss-demo")
    sourceSets.getByName("androidTest").assets.srcDir("../../shared/rss")
    sourceSets.getByName("androidTest").assets.srcDir("../../examples/plugins")

    namespace = "app.iduanju"
    compileSdk = 35
    defaultConfig {
        applicationId = "x.duanj.dj"
        minSdk = MIN_SDK_VERSION
        targetSdk = 35
        // X短剧独立版本线从 1.0.0 起；versionCode 保持递增（上一包 149），
        // 否则已装 x.duanj.dj 的设备会因降级拒绝覆盖安装。
        versionCode = 184
        versionName = "1.0.6"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // 瘦身：默认只打 arm64-v8a（双 ABI 原生库+Chaquopy 约占 30MB）；32 位设备/模拟器用
        // -Pidj.abis=armeabi-v7a 或 arm64-v8a,armeabi-v7a,x86_64 单独出包。
        ndk { abiFilters += providers.gradleProperty("idj.abis").orElse("arm64-v8a").get().split(',').map { it.trim() } }
        // 界面只有中文，库资源只留中文+英文兜底，裁掉其余语言的 resources.arsc 体积。
        resConfigs("zh-rCN", "zh-rTW", "zh-rHK", "en")
    }
    val localKeystore = rootProject.file("../local-plugins/iduanju-local.jks")
    val envKeystore = System.getenv("ANDROID_KEYSTORE_PATH")
    val hasDistributionKeystore = !envKeystore.isNullOrBlank() || localKeystore.isFile
    signingConfigs {
        create("distribution") {
            if (!envKeystore.isNullOrBlank()) {
                storeFile = file(envKeystore)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = "iduanju"
                keyPassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
            } else if (localKeystore.isFile) {
                storeFile = localKeystore
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD") ?: "iduanju-local-sign"
                keyAlias = "iduanju"
                keyPassword = System.getenv("ANDROID_KEYSTORE_PASSWORD") ?: "iduanju-local-sign"
            }
        }
    }
    buildTypes {
        release {
            // 瘦身：R8 裁未用类（图标库大头）+ 资源裁剪；proguard-rules.pro 里 -dontobfuscate
            // 不改名、宿主 API 全 keep，保 TVBox jar/插件/Chaquopy 反射兼容。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (hasDistributionKeystore) "distribution" else "debug")
        }
        debug {
            // Opt-in parallel QA install; never re-sign/uninstall or overwrite the owner's existing app.
            when (providers.gradleProperty("idjIsolatedQa").orNull) {
                "true" -> applicationIdSuffix = ".legadoport"
                "mac" -> applicationIdSuffix = ".legadoportmac" // separate local signer; preserve existing QA/user apps
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Android 5.x lacks java.time / java.nio.file / collection default methods; D8 rewrites them (see desugar_jdk_libs_nio).
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true; compose = true }
    lint {
        // lifecycle 2.9.x lint detector crashes under AGP 8.7.3 Kotlin Analysis API
        disable += "NullSafeMutableLiveData"
        // minSdk 21 起 lintVital 对工程自带的 org.json 报 DuplicatePlatformClasses（APK 内的类优先于平台，运行时无影响），
        // 连同两条已在版本判断之后的常量内联警告一起记入基线；新增的问题仍会报出
        baseline = file("lint-baseline.xml")
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        // 瘦身：sherpa-onnx 运行时（压缩后约 7.5MB）不打包，首次原声识别时随模型下载
        // 官方 AAR 的本机 ABI 切片并校验 SHA-256（见 PlayerTranslate AsrRuntime）。
        jniLibs.excludes += setOf("**/libonnxruntime.so", "**/libsherpa-onnx-jni.so")
    }
    // 推荐插件: the same .idjplugin bundles the iOS app ships (STV/Resources/Plugins), copied at build time
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/idj-assets"))
    sourceSets["main"].java.srcDir(if (withPython) "src/python/java" else "src/nopython/java")
}
// The script runtimes are shared with iOS (shared/tvbox); ios_site is the iOS-only replacement for the pip packages below.
val copyTVBoxScripts by tasks.registering(Sync::class) {
    from(rootProject.file("../shared/tvbox/js"))
    into(layout.buildDirectory.dir("generated/idj-assets/tvbox/js"))
}
val copyTVBoxPython by tasks.registering(Sync::class) {
    from(rootProject.file("../shared/tvbox/py")) { exclude("ios_site/**", "**/__pycache__/**") }
    from("src/python/py")
    into(layout.buildDirectory.dir("generated/tvbox-py"))
}
if (withPython) {
    extensions.configure<com.chaquo.python.ChaquopyExtension> {
        defaultConfig {
            // Python 3.8: the only interpreter for which Chaquopy 15.0.x still ships android_21 wheels (minSdk 21) of
            // lxml / pycryptodome; 3.9+ wheels are android_24 only and fall back to source builds that cannot compile.
            version = "3.8"
            pip {
                // Chaquopy 的仓库放主索引：PyPI 上 lxml / pycryptodome 的更新版本只有源码包，Android 上编译不过；
                // pypi-13.1 是 Chaquopy 15.0.x 对应的仓库地址，升级 Chaquopy 时同步修改。PyPI 与 Chaquo 在慢网络下常超时，放宽 pip 超时与重试。
                options("--index-url", "https://chaquo.com/pypi-13.1", "--extra-index-url", "https://pypi.org/simple", "--timeout", "120", "--retries", "10", "--no-deps")
                // lxml / pycryptodome 锁定在 Chaquopy 仓库提供 android_21 wheel 的版本：更新的版本只有源码包，Android 上编译不过
                // requests 不装 certifi 包（cacert.pem 与 Chaquopy 自带重复约 0.12MB）：--no-deps 后
                // 手工补 urllib3/idna/charset-normalizer。但 PY 脚本会直接 import certifi，
                // src/python/py/certifi shim 自带 cacert.pem 实体，where() 只返回真实存在的文件路径
                // （Chaquopy 自带 CA 包在真机上不是 SSL_CERT_FILE 指向的实体文件，build 148 已踩坑）。
                // --no-deps 下传递依赖手工列全（与原自动解析一致，仅去掉 certifi）。
                listOf(
                    "requests", "urllib3", "idna", "charset-normalizer",
                    "lxml==4.6.3", "chaquopy-libxml2", "chaquopy-libxslt",
                    "pycryptodome==3.9.4", "pyquery==1.4.3", "cssselect",
                    "beautifulsoup4", "soupsieve", "typing-extensions",
                ).forEach { install(it) }
            }
        }
        sourceSets.getByName("main") { setSrcDirs(listOf(layout.buildDirectory.dir("generated/tvbox-py").get().asFile)) }
    }
    tasks.configureEach { if (name.contains("Python") && name != "copyTVBoxPython") dependsOn(copyTVBoxPython) }
}
composeCompiler {
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose_compiler_config.conf"))
}
val copyBundledPlugins by tasks.registering {
    val srcDir = rootProject.file("../STV/Resources/Plugins")
    val outDir = layout.buildDirectory.dir("generated/idj-assets/plugins")
    outputs.dir(outDir)
    doLast {
        val dst = outDir.get().asFile
        dst.deleteRecursively()
        val files = srcDir.takeIf { it.isDirectory }?.listFiles { f -> f.isFile && f.name.endsWith(".idjplugin") }.orEmpty()
        if (files.isNotEmpty()) {
            dst.mkdirs()
            files.forEach { it.copyTo(dst.resolve(it.name), overwrite = true) }
        }
    }
}
val copySharedLicenses by tasks.registering(Sync::class) {
    from(rootProject.file("../STV/Resources/Licenses")) { include("HGCurrentPlayer-*", "Rhino-*", "legado-E-*", "FFmpeg-LGPL-2.1.txt") }
    into(layout.buildDirectory.dir("generated/idj-assets/licenses"))
}
tasks.named("preBuild") { dependsOn(copyBundledPlugins, copySharedLicenses, copyTVBoxScripts, copyTVBoxPython) }
dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    implementation(project(":core"))
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui:1.9.4")
    debugImplementation("androidx.compose.ui:ui-tooling-preview:1.9.4")
    implementation("androidx.compose.foundation:foundation:1.9.4")
    implementation("androidx.compose.animation:animation:1.9.4")
    implementation("androidx.compose.runtime:runtime:1.9.4")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.navigation:navigation-compose:2.8.5")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.10.3")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-effect:1.5.1")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.5.0+1")
    implementation("androidx.media3:media3-ui:1.5.1")
    implementation("androidx.media3:media3-session:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    // TVBox sources: DASH / SmoothStreaming / RTSP / RTMP, picked by format or content type
    implementation("androidx.media3:media3-exoplayer-dash:1.5.1")
    implementation("androidx.media3:media3-exoplayer-smoothstreaming:1.5.1")
    implementation("androidx.media3:media3-exoplayer-rtsp:1.5.1")
    implementation("androidx.media3:media3-datasource-rtmp:1.5.1")
    // OkHttp (HTTP/2) for player requests: some CDNs behind Cloudflare 403 HttpURLConnection (HTTP/1.1 only)
    implementation("androidx.media3:media3-datasource-okhttp:1.5.1")
    // Cronet (Chrome TLS/HTTP2 fingerprint) as the 403 fallback stack: some segment CDNs
    // refuse OkHttp/HttpURLConnection handshakes while the sniffing browser got through.
    // Embedded (no GMS on many CN ROMs); arm64 .so adds ~3.4MB compressed.
    implementation("androidx.media3:media3-datasource-cronet:1.5.1")
    implementation("org.chromium.net:cronet-embedded:141.7340.3")
    // Haze (Apache-2.0): backdrop blur for sticky bars/sheets
    implementation("dev.chrisbanes.haze:haze:1.5.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("wang.harlon.quickjs:wrapper-android:3.2.3")
    // 字幕/声音翻译: bundled ML Kit OCR (Latin/Japanese/Korean); speech recognition is
    // sherpa-onnx (jniLibs + vendored Kotlin API, models download on first use).
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
    // 本机翻译 (ML Kit Translate, models download on first use) + language identification:
    // offline and fast, online endpoints only as fallback.
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")
    // Host API of TVBox jars (com.github.catvod.utils.Json and jars compiled against the host's gson)
    implementation("com.google.code.gson:gson:2.11.0")
    // tv-material 已删：TV 界面实际用 material3，全仓零 androidx.tv 引用。
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("junit:junit:4.13.2")
    testImplementation("net.sf.kxml:kxml2:2.3.0")
    // JVM 字体镜像 fallback 单测（ReaderFontDownloadTest）用，与 core 的 testImplementation 版本一致
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    // 电视端同步流程测试在插桩进程内模拟 WebDAV 服务器，版本与工程里的 OkHttp 一致
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

// Same self-owned Legado port fixtures used by core JVM and iOS tests.
android.sourceSets.getByName("androidTest").assets.srcDir("../../shared/legado-port")
