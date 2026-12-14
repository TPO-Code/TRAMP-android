plugins {
    id("com.android.library")
}

// The AAR is published from this repository alone; its version tracks the client library
// release that implements the 0.6.0 protocol specification.
group = "dev.tramp"
version = "0.3.0"

android {
    namespace = "dev.tramp.android"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
    }

    buildFeatures {
        aidl = true
        buildConfig = false
        androidResources = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        getByName("test") {
            resources.directories.add(rootProject.file("conformance").absolutePath)
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

base {
    archivesName.set("tramp-android")
}

tasks.withType<Test>().configureEach {
    systemProperty("tramp.conformanceDir", rootProject.file("conformance").absolutePath)
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
