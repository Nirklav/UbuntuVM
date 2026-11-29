plugins {
    id("com.android.application") version "9.1.0"
}

val includeUml = providers.gradleProperty("withUml").orNull == "true"
val includeVm = includeUml || providers.gradleProperty("withVm").orNull == "true"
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
    from(qemuRuntime) {
        include("keymaps/en-us")
        into("runtime")
    }
    into(stagedAssets)
}

val umlRuntime = rootProject.layout.buildDirectory.dir("uml-desktop")
val umlBackends = qemuRuntime.map { it.dir("uml") }
val umlNativeFiles = listOf("libuml-kernel.so", "libuml-stub.so", "libuml-supervisor.so", "libuml-framebuffer.so")
val umlBackendFiles = listOf("libuml-network.so", "libuml-graphics.so")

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
        buildConfigField("boolean", "HAS_UML", includeUml.toString())
    }
    buildFeatures.buildConfig = true

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging.jniLibs.useLegacyPackaging = true
    androidResources.noCompress += "imgz"

    if (includeVm) {
        defaultConfig.ndk.abiFilters += "arm64-v8a"
        sourceSets.named("main") {
            assets.directories.add(stagedAssets.get().asFile.path)
            jniLibs.directories.add(qemuRuntime.get().asFile.path)
        }
        packaging.jniLibs.keepDebugSymbols += nativeFiles.map { "**/$it" }
    }
    if (includeUml) {
        sourceSets.named("main") {
            jniLibs.directories.add(umlRuntime.get().asFile.path)
            jniLibs.directories.add(umlBackends.get().asFile.path)
        }
        packaging.jniLibs.keepDebugSymbols += (umlNativeFiles + umlBackendFiles).map { "**/$it" }
    }
}

if (includeVm) {
    val checkVmFiles = tasks.register("checkVmFiles") {
        doLast {
            val guest = ubuntuRuntime.get()
            val native = qemuRuntime.get().dir("arm64-v8a")
            val requiredFiles = guestFiles.map { guest.file(it).asFile } +
                nativeFiles.map { native.file(it).asFile } +
                qemuRuntime.get().file("keymaps/en-us").asFile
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

if (includeUml) {
    val checkUmlFiles = tasks.register("checkUmlDesktopFiles") {
        doLast {
            val runtime = umlRuntime.get().dir("arm64-v8a")
            val backends = umlBackends.get().dir("arm64-v8a")
            val required = umlNativeFiles.map { runtime.file(it).asFile } +
                umlBackendFiles.map { backends.file(it).asFile }
            val missing = required.filter { !it.isFile || it.length() == 0L }
            check(missing.isEmpty()) {
                "Build the UML desktop runtime and Android backends before assembling.\n" +
                        missing.joinToString("\n")
            }
        }
    }
    tasks.named("preBuild") { dependsOn(checkUmlFiles) }
}
