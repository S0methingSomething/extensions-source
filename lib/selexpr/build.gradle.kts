import dev.detekt.gradle.extensions.FailOnSeverity
import kotlinx.kover.gradle.plugin.dsl.CoverageUnit

plugins {
    alias(kei.plugins.library)
    alias(libs.plugins.kotlin.power.assert)
    alias(libs.plugins.detekt)
    alias(libs.plugins.kover)
    alias(libs.plugins.pitest)
}

kotlin {
    explicitApi()

    compilerOptions {
        progressiveMode = true
        allWarningsAsErrors = true
        freeCompilerArgs.addAll("-Wextra", "-Xjsr305=strict")
    }
}

android {
    lint {
        abortOnError = true
        warningsAsErrors = true
        checkAllWarnings = true
        checkTestSources = true
    }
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
    testImplementation(libs.bundles.common)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.kotest.property)

    // pitest(libs.pitest.kotlin) // arcmutate kotlin plugin needs a licence (https://www.arcmutate.com); disabled pending key
}

powerAssert {
    // Only JUnit assertions are instrumented: the engine's single require() call in main
    // stays untouched, so shipped bytecode is identical to a build without this plugin.
    functions = listOf(
        "org.junit.Assert.assertTrue",
        "org.junit.Assert.assertFalse",
        "org.junit.Assert.assertEquals",
        "org.junit.Assert.assertNull",
        "org.junit.Assert.assertNotNull",
    )
}

detekt {
    // detekt 2.0.0-alpha.6 quirk (verified empirically): with buildUponDefaultConfig=true,
    // rules that are inactive in detekt's defaults run unconditionally and ignore
    // active:false in detekt.yml — which would force-enable RedundantVisibilityModifier
    // (contradicts explicitApi) and UseDataClass (contradicts the repo's DTO rules).
    // With false, this project's detekt.yml fully controls rule activation.
    buildUponDefaultConfig = false
    failOnSeverity = FailOnSeverity.Error
    config.setFrom(files("detekt.yml"))
}

// Full type-resolution analysis (detektDebug / detektDebugUnitTest) must gate the check task;
// the light `detekt` task alone skips the classpath-aware rules like ForbiddenMethodCall.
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

kover {
    reports {
        verify {
            rule("Branch coverage floor") {
                bound {
                    minValue = 85
                    coverageUnits = CoverageUnit.BRANCH
                }
            }
        }
    }
}

pitest {
    targetClasses = listOf("keiyoushi.lib.selexpr.*")
    targetTests = listOf("keiyoushi.lib.selexpr.*")
    pitestVersion = libs.versions.pitest.core.get()
    threads = 2
    outputFormats = listOf("HTML", "XML")
    timestampedReports = false
    excludeMockableAndroidJar = true
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("failed", "skipped")
        showStandardStreams = true
    }
}
