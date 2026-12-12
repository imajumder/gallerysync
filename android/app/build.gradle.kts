import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

// The release key is never in the repo: locally it is a git-ignored
// keystore.properties, in CI the workflow writes the same file from secrets.
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) keystorePropertiesFile.inputStream().use { load(it) }
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.galleriesync"
    compileSdk = 37
    // Compose foundation 1.13 is built against API 37.1; targetSdk stays 37, so
    // nothing changes at runtime.
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "com.galleriesync"
        minSdk = 26
        targetSdk = 37
        // The release workflow passes the tag and the run number; a local build
        // keeps the defaults.
        versionCode = (providers.gradleProperty("versionCode").getOrNull() ?: "8").toInt()
        versionName = providers.gradleProperty("versionName").getOrNull() ?: "0.1.7"
    }

    signingConfigs {
        create("release") {
            if (keystorePropertiesFile.exists()) {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // A fresh clone without the key still builds (debug-signed), but the
            // release workflow refuses to publish anything unless the real key
            // is present.
            signingConfig = if (keystorePropertiesFile.exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

ksp {
    arg("room.generateKotlin", "true")
}

// The setup guide copies the real SQL out of the repository at build time, so
// the phone can never show a stale version of setup.sql.
val copySetupSql by tasks.registering(Copy::class) {
    from(rootProject.file("../supabase/setup.sql"))
    into(layout.projectDirectory.dir("src/main/assets"))
}

tasks.named("preBuild") { dependsOn(copySetupSql) }

// The copied asset is a build output, not source.
tasks.named<Delete>("clean") { delete(layout.projectDirectory.dir("src/main/assets/setup.sql")) }

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.work.runtime)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)

    // Video transcoding for the 50 MB upload ceiling; official and Apache-2.0.
    implementation(libs.androidx.media3.transformer)
    implementation(libs.androidx.media3.effect)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.test)
}

// The unit tests read the same JSON as the node harness and the .NET tests.
// They live outside the module, so the path is passed in rather than copied:
// a divergent copy is exactly the failure this avoids.
tasks.withType<Test>().configureEach {
    systemProperty("galleriesync.vectors", rootProject.file("../shared/testvectors").absolutePath)
    testLogging {
        events("passed", "failed", "skipped")
    }
}
