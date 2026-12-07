plugins {
    id("com.android.library")
}

android {
    namespace = "com.nhb.sda"
    compileSdk = 35
    ndkVersion = "27.2.12479018"
    externalNativeBuild.ndkBuild.path = file("src/main/cpp/Android.mk")

    defaultConfig {
        minSdk = 31
        ndk.abiFilters += listOf("arm64-v8a", "x86_64")
        buildConfigField("int", "USER_SERVICE_VERSION", "55")
        consumerProguardFiles("consumer-rules.pro")
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core-notifications"))
    implementation(project(":core-shizuku"))
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.core:core:1.15.0")
    implementation("androidx.lifecycle:lifecycle-common:2.8.3")
    testImplementation("junit:junit:4.13.2")
}
