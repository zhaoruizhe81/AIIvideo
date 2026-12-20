import java.util.Properties

plugins {
    id("com.android.application")
}

// 发布签名从本地 keystore.properties 读取。缺少配置时 release 产物未签名。
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}

// 前端产物的生成目录。见下面 sourceSets["main"] 的注释。
val webviewAssets = layout.buildDirectory.dir("generated/assets/webview")

android {
    namespace = "com.huangguo.mobile"
    compileSdk = 36

    // 声明 NDK 版本，AGP 才会跑 stripDebugSymbols（用 NDK 里那个 llvm-strip）。
    // 不写这一行、本机又没有 NDK 时，strip 任务静默跳过 —— 表现就是
    // libc++_shared.so 带着 7.1MB 的 .debug_info 被打进包里，而构建日志一句不吭。
    ndkVersion = "27.0.12077973"

    // spider 宿主的跨进程通道（ISpiderChannel.aidl）。AGP 8 起 aidl 默认关。
    buildFeatures {
        aidl = true
    }

    defaultConfig {
        applicationId = "com.huangguo.mobile"
        minSdk = 26
        targetSdk = 35
        versionCode = 30001
        versionName = "3.0.1"
        vectorDrawables { useSupportLibrary = true }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    sourceSets["main"].apply {
        // 注意：这里**不是** src/main/assets。
        //
        // 前端源码是 ES2021（247 处 `?.`、1 处 `||=`），而 minSdk 26 的出厂
        // WebView 是 Chrome 58 —— 装到那些机器上每个脚本都在解析阶段就死，
        // 表现是整个 App 白屏（线上 2.0.23 两台设备，14 个文件全部倒在第一处
        // `?.`）。所以包里的 JS 必须是 transpileAssets 降级后的产物。
        //
        // 只留**一个** assets 目录、且它由构建生成：两个 srcDir 撞同名文件时
        // 谁赢取决于合并顺序，那正是「某个分片没打进包」这类静默故障的温床
        // （check-apk.py 的头注释记着同一类事故）。整棵 assets 只有 4.9MB，
        // 拷一次几毫秒，不值得为省这点时间换一个不确定的优先级。
        // setSrcDirs 而不是 srcDirs：`srcDirs(...)` 是**追加**（SourceDirectorySet
        // 的语义），结果 src/main/assets 和生成目录同时在，AGP 直接报
        // "Duplicate resources"。必须整体替换。
        assets.setSrcDirs(listOf(webviewAssets))
    }

    // 单测要读 assets/site-default.json —— 那是内置模板，UserSourceTest 里有一条
    // 用例专门断言「模板不该能当用户配置用」。把它并进 test 的 resources。
    sourceSets["test"].apply {
        resources.srcDirs("src/main/assets", "src/test/resources")
    }

    // libvlc-all 的 AAR 带四个 ABI，全打进去 200MB 起步。
    // 2019 年之后的机器清一色 arm64；32 位机器上 libvlc.so 不出现，
    // VlcPlayerActivity.available() 返回 false，页面自动退回网页播放器。
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a")
            isUniversalApk = false
        }
    }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            if (keystoreProps.isNotEmpty()) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/DEPENDENCIES")

        // 和 manifest 的 android:extractNativeLibs="true" 必须成对出现，否则 Gradle
        // 会警告行为未定义。两条一起决定 so 是「安装时解压到 lib/<abi>/」还是
        // 「不压缩留在 APK 里由链接器 mmap」：
        //
        //   false（旧） 56.0 MB 下载 / 58.7 MB 磁盘
        //   true （现在）26.2 MB 下载 / 81.5 MB 磁盘
        //
        // 换 true 的唯一动机是下载体积省 53% —— libvlc.so 45MB 能 deflate 到 20.7MB。
        // 代价是安装时多解压 54MB、多占 23MB 磁盘。真机实测（23113RKC6C / Android 16）：
        // 冷启动 5 次 311~400ms vs 旧配置 341~414ms，量不出差异；播放路径完全等价。
        // 别看到「解压到磁盘」就以为会拖慢启动 —— 两种配置运行时都是 mmap，没人整份读。
        jniLibs {
            useLegacyPackaging = true
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    testOptions {
        unitTests {
            // android.jar 里没实现的方法是抛 Stub! 的占位。UserSource.validate()
            // 这类纯逻辑测试用不到它们，设成 true 后没实现的方法返回默认值（null/0/false）
            // 而不是抛异常。注意这不会让「真的依赖 Android 的代码」跑通 —— 那种要
            // Robolectric 或仪器测试，见 test/java 下各文件的注释。
            isReturnDefaultValues = true
            // 联网用例默认不跑（CI 不能依赖外网）。手动验真站：
            //   ./gradlew :app:testDebugUnitTest --tests '*Mrds66LiveTest*' -Dhg.live=1
            all {
                it.systemProperty("hg.live", System.getProperty("hg.live", ""))
                it.systemProperty("hg.site", System.getProperty("hg.site", ""))
            }
        }
    }
}

// Android libVLC 3.7.7 读进程代理时忽略 localhost 排除表。仅对构建副本隔离
// 这两个属性，VLC 请求本机，真正的外网请求由中继按系统设置转发。
val vlcArchive by configurations.creating { isTransitive = false }
val localVlc = layout.buildDirectory.file("generated/vlc/aii-vlc.aar")
val prepareVlc by tasks.registering(Exec::class) {
    val script = rootProject.file("scripts/prepare-vlc.py")
    inputs.file(script)
    inputs.files(vlcArchive)
    outputs.file(localVlc)
    doFirst { commandLine("python3", script, vlcArchive.singleFile, localVlc.get().asFile) }
}

dependencies {
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.sparrowwallet:hummingbird:1.8.0")
    implementation("androidx.core:core:1.13.1")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.customview:customview:1.1.0")
    implementation("androidx.webkit:webkit:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.10.0")

    implementation("androidx.room:room-runtime:2.6.1")
    annotationProcessor("androidx.room:room-compiler:2.6.1")

    vlcArchive("org.videolan.android:libvlc-all:3.7.7@aar")
    implementation(files(localVlc).builtBy(prepareVlc))
    // 本地 AAR 不带 Maven 元数据，保留原 POM 的三项依赖。
    implementation("androidx.annotation:annotation:1.7.1")
    implementation("androidx.legacy:legacy-support-v4:1.0.0")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.2.10")

    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("junit:junit:4.13.2")
    // 单测的 classpath 里 android.jar 排在前面，它的 org.json 是空壳
    // （put() 不存值、size() 恒 0）。换成真的实现，否则所有断言都失真 ——
    // 这个坑和旧链路 run.sh 里那条注释是同一个：org.json 必须在 android.jar 之前。
    testImplementation("org.json:json:20231013")
}

// site-web.js 是 site-default.json 的派生产物（浏览器读不了 JSON，页面 CSP 是 connect-src 'none'）。
// 以前由 build.sh 在打包前现生成；现在收进 Gradle，preBuild 自动跑，改完 json 直接出包。
tasks.register<Exec>("genWebConfig") {
    val assetDir = file("src/main/assets")
    val json = File(assetDir, "site-default.json")
    val out = File(assetDir, "site-web.js")
    val gen = rootProject.file("scripts/gen-web-config.py")
    inputs.file(json)
    inputs.file(gen)
    outputs.file(out)
    commandLine("python3", gen.absolutePath, json.absolutePath, out.absolutePath)
    onlyIf { json.exists() }
}

// 前端 JS 降级到 ES2017 + 白屏兜底用到的全部自检都在这个脚本里（见其文件头）。
//
// 声明 inputs/outputs 而不是无脑重跑：改一行 CSS 不该触发整个降级，而改了任意
// 一个 js 或者动了 Babel 版本都必须重跑。少声明一个 input 的后果是「改了源码、
// 包里还是旧的」—— 这个项目已经踩过一次（配置类 assets 要 --rerun-tasks 才更新）。
tasks.register<Exec>("transpileAssets") {
    val src = file("src/main/assets")
    val out = webviewAssets.get().asFile
    inputs.dir(src)
    inputs.file(rootProject.file("scripts/transpile-assets.js"))
    inputs.file(rootProject.file("scripts/js-target-check.js"))
    inputs.file(rootProject.file("tools/babel.standalone.min.js"))
    inputs.file(rootProject.file("tools/acorn.js"))
    outputs.dir(out)
    commandLine("node",
            rootProject.file("scripts/transpile-assets.js").absolutePath,
            "--src", src.absolutePath,
            "--out", out.absolutePath)
    // site-web.js 是 genWebConfig 现生成到源树里的，必须先生成再拷贝。
    dependsOn("genWebConfig")
}

tasks.named("preBuild") { dependsOn("genWebConfig", "transpileAssets") }

