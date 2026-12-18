pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    // -PkotlinOverride=2.4.21 builds with another Kotlin: CodeQL's extractor lags
    // behind new Kotlin releases (codeql.yml). Normal builds use build.gradle.kts.
    providers.gradleProperty("kotlinOverride").orNull?.let { override ->
        resolutionStrategy {
            eachPlugin {
                if (requested.id.id.startsWith("org.jetbrains.kotlin.")) useVersion(override)
            }
        }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "MusicPlayerPro"
include(":app")
