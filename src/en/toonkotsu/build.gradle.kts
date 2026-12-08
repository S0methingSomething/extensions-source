import dev.detekt.gradle.extensions.FailOnSeverity
import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
    alias(libs.plugins.detekt)
}

kotlin {
    compilerOptions {
        progressiveMode = true
        allWarningsAsErrors = true
        freeCompilerArgs.addAll(
            "-Wextra",
            "-Xjsr305=strict",
            // KSP-generated Generated.kt repeats the parent's visibility on overrides
            // (processor lives in the off-limits compiler/ module), so this one
            // -Wextra diagnostic must be suppressed at the flag level.
            "-Xwarning-level=REDUNDANT_VISIBILITY_MODIFIER:disabled",
        )
    }
}

android {
    lint {
        abortOnError = true
        warningsAsErrors = true
        checkAllWarnings = true
        checkTestSources = true
        // ImageDecoder's native libraries are compile-only; the reader app supplies them, not this APK.
        disable += "Aligned16KB"
    }
}

detekt {
    // Same rationale as lib/selexpr: with buildUponDefaultConfig=true, rules that are
    // inactive in detekt's defaults run unconditionally and ignore active:false here.
    buildUponDefaultConfig = false
    failOnSeverity = FailOnSeverity.Error
    config.setFrom(files("detekt.yml"))
}

tasks.named("check") {
    dependsOn(tasks.matching { it.name in setOf("detektDebug", "detektDebugUnitTest") })
}

// Guardrail against silently muting the analysis stack: suppression annotations must be
// approved here (by exact allowlist entry) or the build fails.
val suppressAllowlist = setOf<String>()

// Locals declared inside the register block: top-level script vals referenced from doLast
// capture the build script object, which the configuration cache cannot serialize.
tasks.register("verifyNoSuppressions") {
    group = "verification"
    description = "Fails when @Suppress or @SuppressLint appears outside the approved allowlist."
    val suppressionSources = fileTree("src") { include("**/*.kt") }.files
    val moduleDir = projectDir
    // Script-level vals referenced in doLast capture the build script object,
    // which the configuration cache cannot serialize (Gradle docs), so the
    // allowlist must live inside the task configuration block too.
    val suppressAllowlist = setOf<String>()
    inputs.files(suppressionSources)
    outputs.file(layout.buildDirectory.file("verification/verifyNoSuppressions.txt"))
    doLast {
        val offenders = mutableListOf<String>()
        suppressionSources.forEach { file ->
            file.readLines().forEachIndexed { index, line ->
                val trimmed = line.trimStart()
                val isComment = trimmed.startsWith("//") || trimmed.startsWith("*")
                if (!isComment && (line.contains("@Suppress") || line.contains("@SuppressLint"))) {
                    offenders += "${file.relativeTo(moduleDir)}:${index + 1}: $trimmed"
                }
            }
        }
        val unexpected = offenders.filterNot { entry -> suppressAllowlist.any { entry.contains(it) } }
        check(unexpected.isEmpty()) {
            "Suppression annotations are banned without an explicit allowlist entry:\n" +
                unexpected.joinToString("\n")
        }
        outputs.files.singleFile.apply { parentFile.mkdirs() }.writeText("No suppressions found.\n")
    }
}
tasks.named("check") { dependsOn("verifyNoSuppressions") }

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
    implementation(project(":lib:chapterpolicy"))
    implementation(project(":lib:selexpr"))
    testImplementation(libs.bundles.common)
    testImplementation(libs.junit)
}

// Unit tests do not need extension metadata generated from the main @Source class.
tasks.matching { it.name.startsWith("ksp") && it.name.contains("UnitTest") }.configureEach {
    enabled = false
}

keiyoushi {
    name = "Toonkotsu"
    versionCode = 26
    contentWarning = ContentWarning.MIXED
    pkgName = "s0mething.toonkotsu"

    source {
        lang = "en"
        baseUrl = "https://toonkotsu.com"
    }

    deeplink {
        path("/manga/..*")
        path("/read/..*")
        path("/title/..*")
        path("/tag/..*")
        path("/tags/..*")
        path("/author/..*")
        path("/group/..*")
    }
}

dependencies {
    implementation(project(":lib:imagedecoder"))
}
