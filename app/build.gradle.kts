plugins {
    id("com.android.application") version "9.1.0"
}

val includeVm = providers.gradleProperty("withVm").map(String::toBoolean).orElse(false)
val ubuntuRuntime = rootProject.layout.buildDirectory.dir("ubuntu-runtime")
val qemuRuntime = rootProject.layout.buildDirectory.dir("qemu-android")
val guestFiles = listOf("kernel", "initrd", "system.img.gz")
val nativeFiles = listOf("libqemu-system-aarch64.so", "libubuntuvm-launcher.so")
val stagedAssets = layout.buildDirectory.dir("generated/ubuntuAssets")
val diskAssetName = "system.imgz"
val stageUbuntuAssets = tasks.register<Sync>("stageUbuntuAssets") {
    inputs.property("diskAssetName", diskAssetName)
    from(ubuntuRuntime) {
        include(guestFiles)
        into("runtime")
        // Android's asset merger expands .gz files during packaging.
        rename("^system\\.img\\.gz$", diskAssetName)
    }
    into(stagedAssets)
}

android {
    namespace = "dev.ubuntuvm.app"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "dev.ubuntuvm.app"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging.jniLibs.useLegacyPackaging = true
    androidResources.noCompress += "imgz"

    if (includeVm.get()) {
        defaultConfig.ndk.abiFilters += "arm64-v8a"
        sourceSets.named("main") {
            assets.directories.add(stagedAssets.get().asFile.path)
            jniLibs.directories.add(qemuRuntime.get().asFile.path)
        }
        packaging.jniLibs.keepDebugSymbols += nativeFiles.map { "**/$it" }
    }
}

if (includeVm.get()) {
    val checkVmFiles = tasks.register("checkVmFiles") {
        doLast {
            val guest = ubuntuRuntime.get()
            val native = qemuRuntime.get().dir("arm64-v8a")
            val requiredFiles = guestFiles.map { guest.file(it).asFile } +
                nativeFiles.map { native.file(it).asFile }
            val missing = requiredFiles.filter { !it.isFile || it.length() == 0L }
            check(missing.isEmpty()) {
                "Build the Ubuntu and Android QEMU runtimes before packaging -PwithVm=true.\n" +
                    missing.joinToString("\n")
            }
        }
    }
    stageUbuntuAssets.configure { dependsOn(checkVmFiles) }
    tasks.named("preBuild") { dependsOn(stageUbuntuAssets) }
}
