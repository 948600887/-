import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.example.stockdiary"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.stockdiary"
        // 29 = Android 10。刻意放弃 8.0/8.1/9.0（26–28）：交割单行级原子性依赖
        // `ROLLBACK TO`，而 API 26–28 的 DatabaseUtils 把它误判成 STATEMENT_ABORT
        // 并直接 endTransaction（SQL 不下发），行级回滚失效；29+ 才交给 SQLite 执行。
        minSdk = 29
        targetSdk = 35
        versionCode = 12
        versionName = "1.0.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
        
        // 从 local.properties 读取东方财富妙想 Skill 的 API Key
        // （旧 BuildConfig.API_KEY 全仓零引用、实际只有 EASTMONEY_SKILL_API_KEY 被使用，已删）
        val localProperties = Properties()
        val localPropertiesFile = rootProject.file("local.properties")
        if (localPropertiesFile.exists()) {
            localProperties.load(localPropertiesFile.inputStream())
            buildConfigField("String", "EASTMONEY_SKILL_API_KEY", "\"${localProperties.getProperty("eastmoney_skill_api_key", "")}\"")
        } else {
            buildConfigField("String", "EASTMONEY_SKILL_API_KEY", "\"\"")
        }

        // 瘦身：只打某个 ABI 的原生库，用 `-PabiFilter=arm64-v8a` 触发。
        // 不传 = 出通用包（四个 ABI 全带，模拟器/换机都能装）。
        //
        // 为什么要这个开关：MLKit 中文 OCR（券商截图导入持仓）的
        // libmlkit_google_ocr_pipeline.so 单 ABI 就要 6.8~11.6MB，
        // 通用包里四个 ABI 加起来 41MB —— 而真机只会用到自己那一个。
        // 2026-10-24 实测：通用 debug 包 71.9MB，arm64-only 约 31MB。
        val abiFilter = (project.findProperty("abiFilter") as String?)?.takeIf { it.isNotBlank() }
        ndk {
            if (abiFilter != null) {
                abiFilters += abiFilter
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
        compose = true
        buildConfig = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }
    ksp {
        arg("room.schemaLocation", "$projectDir/schemas")
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        // JVM 单测中 Android 框架方法默认抛 "Method ... not mocked"。
        // AppLogger 走 android.util.Log，而 ViewModel 里有无条件日志调用
        // （如 CalendarViewModel 生成日历后的 AppLogger.d），一旦炸掉会连带整条协程链失败。
        // 这里改为返回默认值，让日志在单测里退化为空操作。
        unitTests.isReturnDefaultValues = true
    }

    sourceSets {
        // Room 导出的 schema JSON（app/schemas/<canonicalName>/<version>.json）必须作为
        // androidTest assets 打进 androidTest APK：MigrationTest 用 MigrationTestHelper
        // 按 schema 文件建基线库（createDatabase(TEST_DB, 1) 读 1.json），不打进 assets
        // 时真机/模拟器会直接因找不到 schema 文件失败（JVM 单测看不到，故此前一直未暴露）。
        getByName("androidTest").assets.srcDir("$projectDir/schemas")
    }
}

tasks.withType<Test>().configureEach {
    // 避免非 ASCII 项目路径导致 Gradle Test Worker 找不到 GradleWorkerMain
    jvmArgs("-Dfile.encoding=UTF-8")
    maxParallelForks = 1
}

dependencies {
    // Jetpack Compose BOM - 与 Kotlin 1.9.24 兼容
    implementation(platform("androidx.compose:compose-bom:2024.02.00"))
    
    // Jetpack Compose
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    // Jetpack Compose（M2 material 全量库已删：全仓仅用 material.icons.*，图标由 icons-extended 传递 icons-core）
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.7.7")

    // Room - 使用 2.6.1 稳定版本
    implementation("androidx.room:room-runtime:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")

    // OkHttp（项目实际全裸 OkHttp：Retrofit 曾经声明但零 import，已删）
    // gson 显式声明：SymbolAliasStore 直接用（此前靠 converter-gson 传递依赖，
    // 删 retrofit 时会连带消失）。版本与删除前 classpath 解析结果一致（2.10.1）。
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.10.1")

    // coroutines 版本显式钉到 1.7.3：原先靠 firebase-bom 间接钉在 1.7.3（该版本本机缓存齐全）。
    // 删掉 firebase 后，compose-runtime 1.6.1 把 coroutines-android 解析到 1.7.1，
    // 而 1.7.1 不在本机缓存、且只在 Maven Central（本机网络拉不下来）——构建直接失败。
    // 钉 1.7.3 同时与 kotlinx-coroutines-test:1.7.3 同线，避免测试/主 classpath 版本漂移。
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    // 不带 logging-interceptor：NetworkClient 用一行式自定义拦截器替代了它的 BASIC 级
    // （见 NetworkClient.networkLogInterceptor 的 KDoc：行数减半 + 非 2xx 提升 WARN），
    // 该依赖只在其 KDoc 里被提及，从未实例化。

    // compose-foundation 由 material3 传递依赖提供，版本由上方 compose-bom 统一管理；
    // 2027-01-02 依赖与构建审查删掉显式 1.6.0 声明（会覆盖 BOM 的 1.6.1，属于冗余版本钉死）。

    // Other
    implementation("androidx.core:core-ktx:1.13.0")
    // 币安 API 密钥加密存储（EncryptedSharedPreferences，底层 Android Keystore + AES-256）。
    // 设备不支持 Keystore 时 BinanceCredentialsManager 自动回退明文，绝不崩。
    implementation("androidx.security:security-crypto:1.0.0")
    // ⚠️ 这四个版本必须和 compose-bom:2024.02.00（Compose 1.6.1 全套）严格对齐。
    // 曾经 lifecycle 用 2.8.0 / activity-compose 用 1.9.0：它们会把 compose-runtime 顶到 1.6.5，
    // 而 BOM 把 compose-ui 钉在 1.6.1 —— runtime 与 ui 不同版本会让 CompositionLocal 传递链断掉，
    // 启动即崩 "CompositionLocal LocalLifecycleOwner not present"（DashboardScreen 首屏就用
    // collectAsStateWithLifecycle）。改其中任何一个，都要回头确认 compose runtime 没被拉高。
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    // 提供 collectAsStateWithLifecycle：App 退到后台时停止收集 Flow，避免后台无谓的重组与数据库查询
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.activity:activity-compose:1.8.2")
    
    // WorkManager
    implementation("androidx.work:work-runtime-ktx:2.9.0")
    implementation("com.google.android.material:material:1.12.0")
    
    // ML Kit 中文文字识别（捆绑版，模型内置在 APK 中，不依赖 Google Play 服务，无需联网下载）
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")

    // HTML解析
    implementation("org.jsoup:jsoup:1.17.2")

    // Testing
    testImplementation("junit:junit:4.13.2")
    // JVM 单测驱动 viewModelScope（Dispatchers.Main 接管）+ MockK 伪造 final 类 / AppContainer
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")
    testImplementation("io.mockk:mockk:1.13.11")
    // JVM 单测里 android.jar 的 org.json 是 stub（optString/optJSONObject 返回 null，
    // 分页/映射逻辑跑不出真实语义），补真 org.json 让东财分红接口的分页与映射可单测
    testImplementation("org.json:json:20231013")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    // androidTest 只有 MigrationTest.kt（import 仅 room-testing / test runner / core），
    // espresso-core / compose ui-test-junit4 / ui-test-manifest 零使用已删。
    // Room 迁移测试：MigrationTestHelper 依赖 androidx.test.runner / core，
    // 显式声明避免只靠 ext:junit 的传递依赖在不同 AGP 下解析不稳。
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test:core:1.5.0")
    androidTestImplementation("androidx.room:room-testing:2.6.1")
    debugImplementation("androidx.compose.ui:ui-tooling")
}