plugins {
    id("com.android.library")
    `maven-publish`
    signing
}

val sdkVersion = "0.2.2"

val centralRelease = providers.gradleProperty("centralRelease").isPresent
group = if (centralRelease) "ke.co.tinker" else "co.ke.tinker"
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
            if (centralRelease) withJavadocJar()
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
        if (centralRelease) {
            repositories {
                maven {
                    name = "central"
                    url = layout.buildDirectory.dir("central").get().asFile.toURI()
                }
            }
        }
        publications {
            register<MavenPublication>("release") {
                from(components["release"])
                artifactId = "payments-android"
                version = sdkVersion
                pom {
                    name.set("Tinker Payments Android SDK")
                    description.set("Android SDK for Tinker payments and Google Play in-app purchases.")
                    val repository = "https://github.com/Tinker-Digital-Ltd/tinker-payments-android-sdk"
                    url.set(repository)
                    developers {
                        developer {
                            name.set("Tinker Digital Ltd")
                            url.set("https://tinker.co.ke")
                        }
                    }
                    scm {
                        url.set(repository)
                        connection.set("scm:git:$repository.git")
                        developerConnection.set("scm:git:ssh://git@github.com/Tinker-Digital-Ltd/tinker-payments-android-sdk.git")
                    }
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
    providers.environmentVariable("SIGNING_KEY").orNull?.takeIf { it.isNotBlank() }?.let { key ->
        signing {
            useInMemoryPgpKeys(key, providers.environmentVariable("SIGNING_PASSWORD").orNull)
            sign(publishing.publications["release"])
        }
    }
}
