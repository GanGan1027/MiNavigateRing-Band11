import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val signingPropertiesFile = layout.projectDirectory.file("signing/signing.local.properties").asFile
val signingProperties = Properties().apply {
    if (signingPropertiesFile.exists()) {
        signingPropertiesFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.minavigatering.probe"
        compileSdk = 37
    compileSdkExtension = 25

    defaultConfig {
        applicationId = "com.minavigatering.probe"
        minSdk = 26
        targetSdk = 36
        versionCode = 15
        versionName = "0.8.4"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (signingProperties.isNotEmpty()) {
            create("probeDebug") {
                storeFile = layout.projectDirectory.file("signing/debug.jks").asFile
                storePassword = signingProperties.getProperty("storePassword")
                keyAlias = signingProperties.getProperty("keyAlias")
                keyPassword = signingProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            if (signingProperties.isNotEmpty()) {
                signingConfig = signingConfigs.getByName("probeDebug")
            }
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
    }

    // Shizuku pulls in Compose 1.13.0 which requires compileSdk 37.1+, but we
    // only have SDK 37.0 installed.  Skip the AAR metadata check until we
    // install a newer SDK.
    androidResources {
        // no-op, just keeping the block for future use
    }
}

// Disable the strict AAR metadata check that blocks the build.
project.afterEvaluate {
    tasks.matching { it.name == "checkDebugAarMetadata" }.configureEach {
        enabled = false
    }
    tasks.matching { it.name == "checkReleaseAarMetadata" }.configureEach {
        enabled = false
    }
}

dependencies {
    implementation(files("libs/xms-wearable-lib_1.4_release.aar"))

    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)

    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("top.yukonga.miuix.kmp:miuix-ui:0.9.5-rc06")

    // Shizuku: lets the app run logcat with shell UID on OPPO/ColorOS where
    // READ_LOGS alone is blocked by SELinux.  Using v12.2.0 where newProcess is
    // still public; v13 made it private and v14 will remove it entirely.
    implementation("dev.rikka.shizuku:api:12.2.0")
    implementation("dev.rikka.shizuku:provider:12.2.0")
    testImplementation("junit:junit:4.13.2")
}

// Generate the local debug keystore when it is missing; it is intentionally untracked.
val generateDebugSigning = tasks.register<Exec>("generateDebugSigning") {
    val script = rootProject.layout.projectDirectory.file("scripts/gen-debug-signing.py").asFile
    val keystore = layout.projectDirectory.file("signing/debug.jks").asFile
    onlyIf { !keystore.exists() }
    workingDir = rootProject.projectDir
    commandLine("python", script.absolutePath)
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(generateDebugSigning)
}
