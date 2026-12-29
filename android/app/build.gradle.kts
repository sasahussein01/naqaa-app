plugins {
    id("com.android.application")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

// APK صغير لمعمارية واحدة: arm64-v8a افتراضيًا (هواتف أندرويد الحديثة،
// ومنها SM-A725F). لبناء المحاكي x86_64 في CI مرّر
// ORG_GRADLE_PROJECT_naqaaAbi=x86_64 في البيئة.
val naqaaAbi: String = (project.findProperty("naqaaAbi") as String?) ?: "arm64-v8a"
val allAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

android {
    namespace = "com.naqaa.naqaa"
    compileSdk = flutter.compileSdkVersion
    ndkVersion = flutter.ndkVersion

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        // TODO: Specify your own unique Application ID (https://developer.android.com/studio/build/application-id.html).
        applicationId = "com.naqaa.naqaa"
        // You can update the following values to match your application needs.
        // For more information, see: https://flutter.dev/to/review-gradle-config.
        minSdk = 26
        targetSdk = flutter.targetSdkVersion
        // Uses the version code from pubspec.yaml. When using split APKs, 1000 * ABI_VERSION
        // is added automatically by Flutter. (https://developer.android.com/studio/build/configure-apk-splits#configure-APK-versions)
        // You can force using the value of versionCode by specifying the `-P force-version-code-ignoring-abi=true`
        // flag during build.
        ndk {
            abiFilters += naqaaAbi
        }
        versionCode = flutter.versionCode
        versionName = flutter.versionName
    }

    // مكتبات ONNX تأتي لكل المعماريات داخل AAR؛ نستبعد ما عدا المختارة
    // حتى لا يتضخم الـAPK بمكتبات لن يعمل عليها الجهاز.
    packaging {
        jniLibs {
            excludes += allAbis.filter { it != naqaaAbi }.map { "lib/$it/**" }
        }
    }

    buildTypes {
        release {
            // TODO: Add your own signing config for the release build.
            // Signing with the debug keys for now, so `flutter run --release` works.
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

flutter {
    source = "../.."
}

dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    implementation("de.sciss:jump3r:1.0.5")
    implementation("androidx.core:core-ktx:1.15.0")
}
