pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://maven.pkg.github.com/RikkaApps/Shizuku") 
    }
}

rootProject.name = "RVC-Fabric-Mobile"
include(":app")
