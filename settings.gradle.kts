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
        // Local sherpa-onnx AAR (app/libs/sherpa-onnx-1.13.8.aar)
        flatDir { dirs(rootDir.resolve("app/libs")) }
    }
}

rootProject.name = "JaKoLiveSubtitle"
include(":app")
