plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val githubRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
val computedVersionCode = if (githubRunNumber > 0) 100 + githubRunNumber else 100
val computedVersionName = if (githubRunNumber > 0) "2.0.$githubRunNumber" else "2.0.0"
val releaseStorePath = System.getenv("ANDROID_KEYSTORE_PATH")

android {
    namespace = "com.youssef.qrmaster"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.youssef.qrmaster"
        minSdk = 26
        targetSdk = 35
        versionCode = computedVersionCode
        versionName = computedVersionName
    }

    signingConfigs {
        create("releaseConfig") {
            if (!releaseStorePath.isNullOrBlank()) {
                storeFile = file(releaseStorePath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            if (!releaseStorePath.isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("releaseConfig")
            }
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
}

val generateOtaBuiltin by tasks.registering {
    val outFile = layout.projectDirectory.file("src/main/assets/ota-builtin.json")
    outputs.file(outFile)
    outputs.upToDateWhen { false }
    doLast {
        val target = outFile.asFile
        target.parentFile.mkdirs()
        target.writeText(
            """
            {
              "bundleVersion": $computedVersionCode,
              "versionName": "$computedVersionName",
              "nativeVersion": 1
            }
            """.trimIndent() + "\n"
        )
    }
}

val syncWebAssets by tasks.registering(Copy::class) {
    dependsOn(generateOtaBuiltin)
    from("${rootProject.projectDir}/index.html")
    from("${rootProject.projectDir}/icon.jpg")
    from("${rootProject.projectDir}/vendor") {
        into("vendor")
    }
    into("${projectDir}/src/main/assets")
}

tasks.named("preBuild") {
    dependsOn(syncWebAssets)
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
}
