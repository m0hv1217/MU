plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.example.visualrecorder"
    compileSdk = 35
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.mumu.collector"
        minSdk = 29
        targetSdk = 35
        versionCode = 16
        versionName = "2.14"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
    }
    // 按芯片架构分包：每台手机只装自己那一份；另出 universal 兜底。
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            isUniversalApk = true
        }
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.datastore.preferences)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.ui.tooling.preview)
    debugImplementation(libs.androidx.ui.tooling)

    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.video)
    implementation(libs.androidx.camera.view)

    testImplementation("junit:junit:4.13.2")
}
// 纯 JVM 的共享协议集成测试。这里直接用 JavaExec，绕开本机 Gradle 9.6/JBR 的
// Test Worker 在 Windows @argfile 环境下无法启动的问题；产物与 assembleDebug 无关。
tasks.register<JavaExec>("hostProtocolTest") {
    group = "verification"
    description = "真实启动本地 socket，验证共享页、401、事件 JSON 与 mp4 完整下载"
    dependsOn("compileDebugUnitTestKotlin")
    val mainClasses = layout.buildDirectory.dir("tmp/kotlin-classes/debug")
    val testClasses = layout.buildDirectory.dir("tmp/kotlin-classes/debugUnitTest")
    classpath = files(
        testClasses,
        mainClasses,
        configurations.getByName("debugUnitTestRuntimeClasspath").filter { file ->
            file.name == "junit-4.13.2.jar" ||
                file.name == "hamcrest-core-1.3.jar" ||
                file.name.startsWith("kotlin-stdlib")
        }
    )
    mainClass.set("org.junit.runner.JUnitCore")
    args("com.example.visualrecorder.share.ShareHttpEngineTest")
}

// 电量守护纯策略自测：直接跑 main()，绕开本机 Gradle Test Worker。
tasks.register<JavaExec>("powerGuardSelfTest") {
    group = "verification"
    description = "验证电量守护策略：电量回差、三档模式、43℃ 温度保护与 5 分钟复测"
    dependsOn("compileDebugKotlin")
    val mainClasses = layout.buildDirectory.dir("tmp/kotlin-classes/debug")
    classpath = files(
        mainClasses,
        configurations.getByName("debugRuntimeClasspath").filter { file ->
            file.name.startsWith("kotlin-stdlib")
        }
    )
    mainClass.set("com.example.visualrecorder.power.PowerGuardPolicySelfTest")
    jvmArgs("-Dfile.encoding=UTF-8")
}

// 蜂群 HiveLink 纯 JVM 自测：附录 F 向量、JCS 边界、声明/节点表、配对状态机、会话与重连。
tasks.register<JavaExec>("hiveSelfTest") {
    group = "verification"
    description = "验证蜂群 HiveLink v0 底座：JCS 向量、签名声明、配对状态机、counter/caps 落盘与会话规则"
    dependsOn("compileDebugKotlin")
    val mainClasses = layout.buildDirectory.dir("tmp/kotlin-classes/debug")
    classpath = files(
        mainClasses,
        configurations.getByName("debugRuntimeClasspath").filter { file ->
            file.name.startsWith("kotlin-stdlib")
        }
    )
    mainClass.set("com.example.visualrecorder.hive.HiveSelfTest")
    jvmArgs("-Dfile.encoding=UTF-8")
}
