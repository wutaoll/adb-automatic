plugins {
    alias(libs.plugins.android.application)
}

val releaseKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")
val releaseStorePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
val releaseKeyAlias = System.getenv("ANDROID_KEY_ALIAS")
val releaseKeyPassword = System.getenv("ANDROID_KEY_PASSWORD")
val hasReleaseSigning = !releaseKeystorePath.isNullOrBlank() &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

android {
    namespace = "io.github.wutaoll.adbautomatic"
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "io.github.wutaoll.adbautomatic"
        minSdk = 29
        targetSdk = 37
        versionCode = 27001
        versionName = "0.27.1"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = if (hasReleaseSigning) {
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

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildFeatures {
        buildConfig = true
    }

}

val adbShimSourceDir = layout.projectDirectory.dir("src/main/jni")
val adbShimWorkDir = layout.buildDirectory.dir("adb-shim")
val adbShimOutputDir = layout.buildDirectory.dir("generated/adbShimJniLibs")
val adbShimAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
val ndkBuildName = if (
    System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
) {
    "ndk-build.cmd"
} else {
    "ndk-build"
}
val ndkDirectory = androidComponents.sdkComponents.ndkDirectory.get().asFile
val ndkBuildExecutable = File(ndkDirectory, ndkBuildName)

val buildAdbShim = tasks.register<Exec>("buildAdbShim") {
    group = "build"
    description = "Builds the native adb compatibility helper for the module runtime."
    inputs.dir(adbShimSourceDir)
    outputs.dir(adbShimWorkDir)
    workingDir = layout.projectDirectory.asFile
    commandLine(
        ndkBuildExecutable.absolutePath,
        "NDK_PROJECT_PATH=null",
        "APP_BUILD_SCRIPT=${adbShimSourceDir.file("Android.mk").asFile.absolutePath}",
        "APP_APPLICATION_MK=${adbShimSourceDir.file("Application.mk").asFile.absolutePath}",
        "NDK_DEBUG=0",
        "APP_PLATFORM=android-29",
        "NDK_OUT=${adbShimWorkDir.get().asFile.resolve("obj").absolutePath}",
        "NDK_LIBS_OUT=${adbShimWorkDir.get().asFile.resolve("libs").absolutePath}",
        "adb_shim",
    )
}

val prepareAdbShim = tasks.register<Sync>("prepareAdbShim") {
    group = "build"
    description = "Packages the adb helper executables as native libraries for APK extraction."
    dependsOn(buildAdbShim)
    from(adbShimWorkDir.map { it.dir("obj/local") }) {
        include(*adbShimAbis.map { "$it/adb_shim" }.toTypedArray())
        includeEmptyDirs = false
        eachFile {
            val abi = relativePath.segments.first()
            relativePath = org.gradle.api.file.RelativePath(true, abi, "libadb.so")
        }
    }
    into(adbShimOutputDir)
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(prepareAdbShim) { task ->
            task.destinationDirectory
        }
    }
}

dependencies {
    implementation(libs.dadb)
    testImplementation(libs.junit)
}

