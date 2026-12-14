plugins {
    id("com.android.application")
}

android {
    namespace = "dev.tramp.server"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.tramp.server"
        minSdk = 29
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        getByName("test") {
            // The canonical protocol fixtures live at the repository root and are copied
            // byte-identically into the client repositories.
            resources.directories.add(rootProject.file("conformance").absolutePath)
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources.excludes += setOf("META-INF/LICENSE*", "META-INF/NOTICE*")
    }
}

tasks.withType<Test>().configureEach {
    systemProperty("tramp.conformanceDir", rootProject.file("conformance").absolutePath)
    // Unit tests exercise the transport-independent core and the loopback TCP/TLS binding.
    // They must not depend on a device, an emulator or physical MIDI hardware.
    maxHeapSize = "1g"
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
