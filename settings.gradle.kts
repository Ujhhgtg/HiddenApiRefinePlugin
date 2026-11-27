@file:Suppress("UnstableApiUsage")

include(":gradle-plugin")
include(":annotation-processor")
include(":annotation")
include(":runtime")

pluginManagement {
    repositories {
        mavenCentral()
        google()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
    }
    versionCatalogs {
        create("libs") {
            val agp = "9.5.2"
            val service = "1.1.1"
            val asm = "9.11.1"
            val junit = "6.1.3"

            library("android-gradle", "com.android.tools.build:gradle:$agp")
            library("google-service-compiler", "com.google.auto.service:auto-service:$service")
            library("google-service-annotation", "com.google.auto.service:auto-service-annotations:$service")
            library("asm-all", "org.ow2.asm:asm-commons:$asm")
            library("junit-jupiter", "org.junit.jupiter:junit-jupiter:$junit")
        }
    }
}
