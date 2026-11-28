pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "UbuntuVM"
include(":app")
if (providers.gradleProperty("withUmlProbe").orNull == "true") {
    include(":uml-probe")
}
if (providers.gradleProperty("withUmlProbe").orNull == "true") {
    include(":uml-probe")
}
