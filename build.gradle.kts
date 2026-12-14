// TRAMP-Server: Android proxy service for native MIDI endpoints.
//
// Android Gradle plugin 9 has built-in Kotlin support, so no Kotlin Android plugin is
// applied anywhere in this build.
plugins {
    id("com.android.application") version "9.3.0" apply false
}

tasks.register("clean", Delete::class) {
    delete(rootProject.layout.buildDirectory)
}
