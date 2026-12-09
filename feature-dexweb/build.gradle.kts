plugins {
    id("com.android.library")
}

android {
    namespace = "dev.dexweb"
    compileSdk = 35

    defaultConfig {
        minSdk = 31
        consumerProguardFiles("consumer-rules.pro")
    }

    buildFeatures { aidl = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core-notifications"))
    implementation(project(":core-shizuku"))
    implementation(project(":feature-display"))
    compileOnly("androidx.annotation:annotation:1.3.0")
}
