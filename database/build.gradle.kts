plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.parcelize)
}

android {
    namespace = "com.kunzisoft.keepass.database"
    compileSdk = 36

    defaultConfig {
        minSdk = 19

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    packaging {
        resources {
            // Bouncy castle bug https://github.com/bcgit/bc-java/issues/1685
            pickFirsts.add("META-INF/versions/9/OSGI-INF/MANIFEST.MF")
            // Same MIT license file in bcprov, bcutil and bcpkix since 1.85
            pickFirsts.add("META-INF/LICENSE.md")
        }
    }
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    // Desktop JDK restricts HttpURLConnection.requestMethod to a fixed whitelist;
    // WebDavClient uses a reflective fallback for PROPFIND in JVM unit tests.
    // Android's OkHttp-backed implementation needs no opens.
    jvmArgs("--add-opens=java.base/java.net=ALL-UNNAMED")
}

dependencies {
    // Time
    implementation(libs.joda.time)
    // Apache Commons
    implementation(libs.commons.io)

    api(project(":crypto"))

    // Tests
    androidTestImplementation(libs.androidx.test.runner)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
}
