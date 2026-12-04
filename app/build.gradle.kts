plugins {
    id("com.android.application") version "9.1.0"
}

val includeVm = providers.gradleProperty("withVm").orNull == "true" ||
    providers.gradleProperty("withUml").orNull == "true"
val windowProbe = providers.gradleProperty("windowProbe").orNull == "true"
check(!windowProbe || includeVm) { "Build the window probe with -PwithVm=true." }
val ubuntuRuntime = rootProject.layout.buildDirectory.dir("ubuntu-runtime")
val ubuntuImage = if (windowProbe) ubuntuRuntime.map { it.dir("window-probe") } else ubuntuRuntime
val androidBackends = rootProject.layout.buildDirectory.dir("qemu-android")
val umlRuntime = rootProject.layout.buildDirectory.dir("uml-desktop")
val nativeRuntime = listOf(
    androidBackends to listOf("libubuntuvm-launcher.so"),
    androidBackends.map { it.dir("uml") } to listOf("libuml-network.so"),
    androidBackends.map { it.dir(if (windowProbe) "window-probe/uml" else "uml") } to
        listOf("libuml-graphics.so"),
    umlRuntime to listOf("libuml-kernel.so", "libuml-stub.so", "libuml-supervisor.so", "libuml-framebuffer.so"),
)
val stagedAssets = layout.buildDirectory.dir("generated/ubuntuAssets")
val stagedNative = layout.buildDirectory.dir("generated/umlJniLibs")
val diskFileName = "system.img.gz"
val diskAssetName = "system.imgz"
val integrationFileName = "integration.cpio.gz"
val integrationAssetName = "integration.cpioz"
val stageUbuntuAssets = tasks.register<Sync>("stageUbuntuAssets") {
    from(ubuntuImage) {
        include(diskFileName)
        into("runtime")
        // Android's asset merger expands .gz files during packaging.
        rename { diskAssetName }
    }
    from(ubuntuRuntime) {
        include(integrationFileName)
        into("runtime")
        rename { integrationAssetName }
    }
    into(stagedAssets)
}
val stageUmlNative = tasks.register<Sync>("stageUmlNative") {
    for ((directory, libraries) in nativeRuntime) {
        from(directory) { include(libraries.map { "arm64-v8a/$it" }) }
    }
    into(stagedNative)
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
        versionCode = 2
        versionName = "0.2.0"
    }

    if (windowProbe) {
        buildTypes.named("debug") { applicationIdSuffix = ".windowprobe" }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging.jniLibs.useLegacyPackaging = true
    androidResources.noCompress += listOf("imgz", "cpioz")

    if (includeVm) {
        defaultConfig.ndk.abiFilters += "arm64-v8a"
        sourceSets.named("main") {
            assets.directories.add(stagedAssets.get().asFile.path)
            jniLibs.directories.add(stagedNative.get().asFile.path)
        }
        packaging.jniLibs.keepDebugSymbols += nativeRuntime.flatMap { (_, libraries) ->
            libraries.map { "**/$it" }
        }
    }
}

if (windowProbe) {
    androidComponents.beforeVariants(androidComponents.selector().withBuildType("release")) {
        it.enable = false
    }
}

if (includeVm) {
    val checkVmFiles = tasks.register("checkVmFiles") {
        doLast {
            val requiredFiles = listOf(
                ubuntuImage.get().file(diskFileName).asFile,
                ubuntuRuntime.get().file(integrationFileName).asFile,
            ) +
                nativeRuntime.flatMap { (directory, libraries) ->
                    val abi = directory.get().dir("arm64-v8a")
                    libraries.map { abi.file(it).asFile }
                }
            val missing = requiredFiles.filter { !it.isFile || it.length() == 0L }
            check(missing.isEmpty()) {
                "Build the Ubuntu guest image, UML desktop runtime, and Android UML services before packaging.\n" +
                    missing.joinToString("\n")
            }
        }
    }
    stageUbuntuAssets.configure { dependsOn(checkVmFiles) }
    stageUmlNative.configure { dependsOn(checkVmFiles) }
    tasks.named("preBuild") { dependsOn(stageUbuntuAssets, stageUmlNative) }
}
