plugins {
    alias(kei.plugins.library)
}

android {
    sourceSets {
        named("test") {
            java.directories.clear()
            java.directories.add("test")
            kotlin.directories.clear()
            kotlin.directories.add("test")
        }
    }
}

dependencies {
    api(project(":lib:selexpr"))
    implementation(libs.coroutines.core)

    testImplementation(libs.bundles.common)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation("io.kotest:kotest-property:6.2.7")
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("failed", "skipped")
        showStandardStreams = true
    }
}
