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
        // sherpa-onnx publishes its libraries as GitHub release files.
        ivy("https://github.com/k2-fsa/sherpa-onnx/releases/download") {
            patternLayout { artifact("v[revision]/[artifact]-[revision].[ext]") }
            metadataSources { artifact() }
            content { includeGroup("k2fsa") }
        }
    }
}
rootProject.name = "whispervi"
include(":core", ":cli")

// The CLI must build on computers without the Android SDK: -PcliOnly
if (!providers.gradleProperty("cliOnly").isPresent) include(":app")
