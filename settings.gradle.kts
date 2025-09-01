pluginManagement {
    plugins {
	 id("com.android.application") version "8.1.1"
    }
    repositories {
        google()
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "RetroCalc"
include(":app")
