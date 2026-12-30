import java.util.Properties

// The Android part: the USB cable, drawing PDFs and photos, staying alive, and the screens.
plugins { id("com.android.application") }

val keys = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "app.printburrow"
    compileSdk = 36
    defaultConfig {
        applicationId = "app.printburrow"
        // Android 5.0 is the first version that can draw PDF pages by itself.
        minSdk = 21
        targetSdk = 36
        versionCode = 2
        versionName = "1.1"
    }
    signingConfigs {
        if (keys.isNotEmpty()) create("release") {
            storeFile = rootProject.file(keys.getProperty("storeFile"))
            storePassword = keys.getProperty("storePassword")
            keyAlias = keys.getProperty("keyAlias")
            keyPassword = keys.getProperty("keyPassword")
            // The old signature kind as well, which Android 5 and 6 need.
            enableV1Signing = true
        }
    }
    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_11; targetCompatibility = JavaVersion.VERSION_11 }
    buildFeatures { buildConfig = true }
    lint { checkDependencies = true; abortOnError = true; disable += listOf("GradleDependency", "OldTargetApi", "AndroidGradlePluginVersion", "SetTextI18n", "NewerVersionAvailable") }
    packaging { resources { excludes += listOf("META-INF/**", "kotlin/**", "DebugProbesKt.bin") } }
}

dependencies { implementation(project(":core")) }
