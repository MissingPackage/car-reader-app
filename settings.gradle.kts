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
rootProject.name = "car-reader"
include(":core", ":brands:vag", ":brands:stellantis", ":brands:toyota", ":brands:ford", ":brands:mercedes", ":brands:smart", ":sim", ":app")
