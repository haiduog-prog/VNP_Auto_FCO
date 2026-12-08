import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun escapeBuildConfigString(value: String): String {
    return value.replace("\\", "\\\\").replace("\"", "\\\"")
}

val defaultTelegramBotToken = escapeBuildConfigString(
    localProps.getProperty("telegram.bot.token", "").trim()
)
val defaultTelegramChatId = escapeBuildConfigString(
    localProps.getProperty("telegram.chat.id", "").trim()
)
val defaultTelegramThreadId = escapeBuildConfigString(
    localProps.getProperty("telegram.thread.id", "").trim()
)

android {
    namespace = "com.fco.autoupgrader"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.fco.autoupgrader"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Token Telegram trong local.properties chỉ được nhúng vào bản debug (dùng trên máy mình).
        // Bản release để trống, tránh lộ token khi chia sẻ APK; người dùng nhập token trong app.
        buildConfigField("String", "DEFAULT_TELEGRAM_BOT_TOKEN", "\"\"")
        buildConfigField("String", "DEFAULT_TELEGRAM_CHAT_ID", "\"\"")
        buildConfigField("String", "DEFAULT_TELEGRAM_THREAD_ID", "\"\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        debug {
            buildConfigField("String", "DEFAULT_TELEGRAM_BOT_TOKEN", "\"$defaultTelegramBotToken\"")
            buildConfigField("String", "DEFAULT_TELEGRAM_CHAT_ID", "\"$defaultTelegramChatId\"")
            buildConfigField("String", "DEFAULT_TELEGRAM_THREAD_ID", "\"$defaultTelegramThreadId\"")
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
