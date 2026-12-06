plugins {
    alias(libs.plugins.android.application)
}

val publicBuild = providers.gradleProperty("publicBuild").map(String::toBooleanStrict).orElse(false).get()
val updateToken = if (publicBuild) "" else providers.environmentVariable("ANDROID_RELEASE_READ_TOKEN").orElse("").get().trim()
val releaseRepository = if (publicBuild) "" else providers.environmentVariable("ANDROID_RELEASE_REPOSITORY").orElse("").get().trim()
require(releaseRepository.isEmpty() || releaseRepository.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) { "Invalid ANDROID_RELEASE_REPOSITORY" }
val escapedUpdateToken = updateToken.replace("\\", "\\\\").replace("\"", "\\\"")

val appVersion = providers.gradleProperty("appVersion").orElse("1.0.0").get()
val appVersionParts = appVersion.split(".").map(String::toInt)
require(appVersionParts.size == 3 && appVersionParts.all { it in 0..999 }) {
    "appVersion must use MAJOR.MINOR.PATCH with each part between 0 and 999"
}
val computedVersionCode = appVersionParts[0] * 1_000_000 + appVersionParts[1] * 1_000 + appVersionParts[2]

android {
    sourceSets.getByName("main").java.directories.add(if (publicBuild) "src/public/java" else "src/private/java")
    if (publicBuild) sourceSets.getByName("main").assets.directories.add("src/public/assets")
    namespace = "kr.stonecold.removeemergencycall"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }
    defaultConfig {
        manifestPlaceholders["updaterEnabled"] = (!publicBuild).toString()
        applicationId = "kr.stonecold.removeemergencycall"
        minSdk = 30
        targetSdk = 37
        versionCode = computedVersionCode
        versionName = appVersion
        buildConfigField("String", "GITHUB_TOKEN", "\"$escapedUpdateToken\"")
        buildConfigField("String", "RELEASE_REPOSITORY", "\"$releaseRepository\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        create("release") {
            val releaseStore = providers.gradleProperty("keystoreFile")
                .map(::File)
                .orElse(File(projectDir, "release-keystore.jks"))
                .get()
            storeFile = releaseStore
            storePassword = System.getenv("KEY_STORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }
    buildTypes {
        release {
            optimization {
                enable = true
                // Keep Kotlin runtime classes out of R8 package-scoped optimization.
                // Optimizing kotlin.** caused IllegalAccessError on app startup on Android 16.
                packageScope = setOf("androidx.**", "kotlinx.**")
            }
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    compileOnly(libs.libxposed.api)
}
