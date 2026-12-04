plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

val samsungJars = fileTree("libs") { include("spenremote-*.jar", "sdk-*.jar") }
val hasSamsungSdk = samsungJars.any { it.name.startsWith("spenremote-") } &&
    samsungJars.any { it.name.startsWith("sdk-") }
if (providers.gradleProperty("requireSpenSdk").orNull == "true") {
    check(hasSamsungSdk) { "Place Samsung's spenremote-*.jar and sdk-*.jar in feature-spen/libs." }
}

android {
    namespace = "vn.spenairmouse.dex"
    compileSdk = 35
    ndkVersion = "27.2.12479018"
    externalNativeBuild.ndkBuild.path = file("src/main/jni/Android.mk")

    defaultConfig {
        minSdk = 31
        buildConfigField("boolean", "HAS_SPEN_SDK", hasSamsungSdk.toString())
        buildConfigField("int", "USER_SERVICE_VERSION", "15")
        ndk.abiFilters += listOf("arm64-v8a", "x86_64")
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        aidl = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":core-notifications"))
    api("androidx.activity:activity:1.10.1")
    implementation(project(":core-shizuku"))
    if (hasSamsungSdk) implementation(samsungJars)
    testImplementation("junit:junit:4.13.2")
}
