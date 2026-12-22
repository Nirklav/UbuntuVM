import java.io.File
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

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
val manifestFileName = "runtime.sha256"
val baseManifestName = "base-runtime.sha256"
val runtimeManifest = ubuntuRuntime.map { it.file(manifestFileName) }
val imageManifest = ubuntuImage.map { it.file(manifestFileName) }

fun readRuntimeHashes(file: File, contents: ByteArray, names: Set<String>): Map<String, String> {
    val lines = contents.toString(Charsets.UTF_8).trimEnd('\r', '\n').lines()
    val hashLine = Regex("([0-9a-f]{64})  ([a-z0-9.-]+)")
    val hashes = lines.mapNotNull { line ->
        hashLine.matchEntire(line)?.destructured?.let { (hash, name) -> name to hash }
    }.toMap()
    check(lines.size == names.size && hashes.keys == names) {
        "Invalid Ubuntu runtime checksum manifest at $file. Rebuild the selected guest runtime."
    }
    return hashes
}

fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    DigestInputStream(file.inputStream(), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
    return HexFormat.of().formatHex(digest.digest())
}

val stageUbuntuAssets = tasks.register<Sync>("stageUbuntuAssets") {
    // The published files can be replaced while Gradle is copying them. Verify the staged bytes.
    outputs.upToDateWhen { false }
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
    doLast {
        val baseFile = runtimeManifest.get().asFile
        val baseContents = baseFile.readBytes()
        val assetNames = setOf(diskFileName, integrationFileName)
        val baseHashes = readRuntimeHashes(baseFile, baseContents, assetNames)
        val hashes = if (windowProbe) {
            val probeFile = imageManifest.get().asFile
            val probeHashes = readRuntimeHashes(probeFile, probeFile.readBytes(), assetNames + baseManifestName)
            val baseHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(baseContents))
            check(probeHashes[baseManifestName] == baseHash &&
                probeHashes[integrationFileName] == baseHashes[integrationFileName]) {
                "The window probe was built from a different Ubuntu runtime. Run prepare-window-probe.sh again."
            }
            probeHashes
        } else {
            baseHashes
        }
        val runtimeAssets = destinationDir.resolve("runtime")
        for ((asset, source) in mapOf(diskAssetName to diskFileName, integrationAssetName to integrationFileName)) {
            val staged = runtimeAssets.resolve(asset)
            check(staged.isFile && sha256(staged) == hashes.getValue(source)) {
                "Staged Ubuntu asset $source does not match its build manifest. Finish rebuilding the selected guest runtime before packaging."
            }
        }
    }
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

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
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
                imageManifest.get().asFile,
                runtimeManifest.get().asFile,
            ) +
                nativeRuntime.flatMap { (directory, libraries) ->
                    val abi = directory.get().dir("arm64-v8a")
                    libraries.map { abi.file(it).asFile }
                }
            val missing = requiredFiles.distinct().filter { !it.isFile || it.length() == 0L }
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
