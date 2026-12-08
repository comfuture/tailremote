plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Keep the Android version in lockstep with the desktop hosts (windows/CMakeLists.txt).
val hostVersion: String = Regex("""TAILREMOTE_VERSION\s+"([0-9]+\.[0-9]+\.[0-9]+)"""")
    .find(rootProject.file("../windows/CMakeLists.txt").readText())
    ?.groupValues?.get(1) ?: "1.0.0"

android {
    namespace = "com.tailremote.android"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.tailremote.android"
        minSdk = 26
        targetSdk = 35
        versionName = hostVersion
        versionCode = hostVersion.split('.').fold(0) { acc, part -> acc * 100 + part.toInt() }

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=none"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
    }
    packaging {
        jniLibs.useLegacyPackaging = false
    }
}

// The browser viewer is shared with the macOS and Windows hosts: package ../web as assets/web.
abstract class SyncWebAssets : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val webDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val fs: FileSystemOperations

    @TaskAction
    fun sync() {
        fs.sync {
            from(webDir)
            into(outputDir.dir("web"))
        }
    }
}

androidComponents {
    onVariants { variant ->
        val task = tasks.register<SyncWebAssets>("sync${variant.name.replaceFirstChar { it.uppercase() }}WebAssets") {
            webDir.set(rootProject.layout.projectDirectory.dir("../web"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(task, SyncWebAssets::outputDir)
    }
}
