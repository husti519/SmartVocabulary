import java.util.Properties

plugins {
    id("com.android.application") version "8.13.2"
    id("org.jetbrains.kotlin.android") version "2.3.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.21"
    id("org.jetbrains.kotlin.plugin.serialization") version "2.3.21"
}

val localSettings = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use(::load)
}
val supabaseUrl = localSettings.getProperty("supabase.url", "").trim().trimEnd('/')
val supabaseKey = localSettings.getProperty("supabase.publishableKey", "").trim()
require(
    (supabaseUrl.isEmpty() && supabaseKey.isEmpty()) ||
        (supabaseUrl.matches(Regex("https://[A-Za-z0-9.-]+(?::[0-9]+)?")) &&
            supabaseKey.matches(Regex("sb_publishable_[A-Za-z0-9_-]+"))),
) { "Set an HTTPS supabase.url and a Supabase publishable key in android/local.properties." }

android {
    namespace = "com.smartvocabulary.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.smartvocabulary.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 10
        versionName = "0.6.3"
        buildConfigField("String", "SUPABASE_URL", "\"$supabaseUrl\"")
        buildConfigField("String", "SUPABASE_PUBLISHABLE_KEY", "\"$supabaseKey\"")
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation(platform("io.github.jan-tennert.supabase:bom:3.9.0"))
    implementation("io.github.jan-tennert.supabase:auth-kt") {
        exclude(group = "androidx.lifecycle", module = "lifecycle-process")
    }
    implementation("io.github.jan-tennert.supabase:postgrest-kt") {
        exclude(group = "androidx.lifecycle", module = "lifecycle-process")
    }
    implementation("io.github.jan-tennert.supabase:functions-kt") {
        exclude(group = "androidx.lifecycle", module = "lifecycle-process")
    }
    implementation("androidx.lifecycle:lifecycle-process:2.10.0") {
        because("Supabase uses ProcessLifecycleOwner and Lifecycle 2.10 supports compileSdk 36")
    }
    implementation("io.ktor:ktor-client-android:3.6.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("io.ktor:ktor-client-mock:3.6.0")
}
