plugins {
    id("com.android.application") version "9.1.0"
}

val runtime = rootProject.layout.buildDirectory.dir("uml-android")
val nativeFiles = listOf("libuml-kernel.so", "libuml-stub.so", "libuml-launcher.so")
val probeAssets = layout.buildDirectory.dir("generated/probeAssets")

val checkUmlFiles = tasks.register("checkUmlFiles") {
    doLast {
        val directory = runtime.get()
        val required = listOf(directory.file("probe.cpio").asFile) +
                nativeFiles.map { directory.file("arm64-v8a/$it").asFile }
        val missing = required.filter { !it.isFile || it.length() == 0L }
        check(missing.isEmpty()) {
            "Build the UML probe runtime with build-uml/build-probe.sh before packaging.\n" +
                    missing.joinToString("\n")
        }
    }
}
val stageProbeAssets = tasks.register<Sync>("stageProbeAssets") {
    dependsOn(checkUmlFiles)
    from(runtime) { include("probe.cpio") }
    into(probeAssets)
}

android {
    namespace = "dev.ubuntuvm.umlprobe"
    compileSdk {
        version = release(36) { minorApiLevel = 1 }
    }
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "dev.ubuntuvm.umlprobe"
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk.abiFilters += "arm64-v8a"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging.jniLibs.useLegacyPackaging = true
    packaging.jniLibs.keepDebugSymbols += nativeFiles.map { "**/$it" }
    sourceSets.named("main") {
        assets.directories.add(probeAssets.get().asFile.path)
        jniLibs.directories.add(runtime.get().asFile.path)
    }
}

tasks.named("preBuild") { dependsOn(stageProbeAssets) }
