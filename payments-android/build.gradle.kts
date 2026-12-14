plugins {
    id("com.android.library")
    `maven-publish`
}

val sdkVersion = "0.2.1"

group = "co.ke.tinker"
version = sdkVersion

android {
    namespace = "co.ke.tinker.payments.android"
    compileSdk = 36

    defaultConfig {
        minSdk = 23
        consumerProguardFiles("consumer-rules.pro")
        buildConfigField("String", "SDK_VERSION", "\"$sdkVersion\"")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    api("com.android.billingclient:billing-ktx:9.2.1")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.browser:browser:1.10.0")
    implementation("com.google.android.gms:play-services-wallet:20.0.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("org.json:json:20250517")
}

afterEvaluate {
    publishing {
        publications {
            register<MavenPublication>("release") {
                from(components["release"])
                groupId = "co.ke.tinker"
                artifactId = "payments-android"
                version = sdkVersion
                pom {
                    name.set("Tinker Payments Android SDK")
                    url.set("https://github.com/Tinker-Digital-Ltd/tinker-payments-android-sdk")
                    licenses {
                        license {
                            name.set("MIT License")
                            url.set("https://opensource.org/licenses/MIT")
                        }
                    }
                }
            }
        }
    }
}
