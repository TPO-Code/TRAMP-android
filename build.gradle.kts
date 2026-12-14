// TRAMP-android: reusable client library for the local TRAMP service.
//
// Android Gradle plugin 9 provides built-in Kotlin support; the Kotlin Android plugin is not
// applied anywhere in this build.
plugins {
    id("com.android.library") version "9.3.0" apply false
}

tasks.register("clean", Delete::class) {
    delete(rootProject.layout.buildDirectory)
}
