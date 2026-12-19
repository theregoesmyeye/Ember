pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories {
        google(); mavenCentral()
        // sherpa-onnx (Whisper voice-in) is not on Maven Central;
        // JitPack is its official Android route. Pinned version in
        // the catalog, because floating versions are how CI dies.
        maven { url = uri("https://jitpack.io") }
    } }
rootProject.name = "Ember"
include(":app")
