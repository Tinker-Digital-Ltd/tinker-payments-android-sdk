plugins {
    id("com.android.application")
}

android {
    namespace = "co.ke.tinker.payments.sample"
    compileSdk = 36

    defaultConfig {
        applicationId = "co.ke.tinker.payments.sample"
        minSdk = 23
        targetSdk = 36
        versionCode = 1
        versionName = "0.2.2"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(project(":payments-android"))
}
