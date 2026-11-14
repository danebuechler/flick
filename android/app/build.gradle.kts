plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Gesture thresholds live in /protocol/gesture.json; copy them into the APK's assets.
val copyGestureSpec by tasks.registering(Copy::class) {
    from(rootProject.file("../protocol/gesture.json"))
    into(layout.buildDirectory.dir("generated/flickAssets"))
}

android {
    namespace = "org.flick.android"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.flick.android"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    sourceSets {
        getByName("main").assets.srcDir(file("build/generated/flickAssets"))
        // JVM unit tests read the same spec file.
        getByName("test").resources.srcDir(rootProject.file("../protocol"))
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

tasks.named("preBuild") { dependsOn(copyGestureSpec) }

dependencies {
    val bom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(bom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-process:2.10.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")          // Apache-2.0
    implementation("org.bouncycastle:bcprov-jdk18on:1.80.2")        // MIT

    // Test-only (approved): JUnit 4 is EPL-1.0 and is not packaged into the app.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")                    // public domain; real org.json on the JVM
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:core:1.7.0")
}
