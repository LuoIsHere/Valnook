// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.room) apply false
    alias(libs.plugins.detekt) apply false
}

// ---------------------------------------------------------------------------------------------------------------------
// One definition of what gets checked, used the same way on a developer's machine and in CI (.github/workflows/ci.yml).
// The modules are found here rather than listed, so a new module is checked without touching anything else.
//
//   ./gradlew quickCheck    builds every module, runs every JVM unit test, Android lint and detekt, checks the
//                           cross-platform code rules, compiles the device tests without running them, and
//                           syntax-checks the web admin's scripts. Needs no device.
//   ./gradlew deviceTests   runs the device tests of every module that has them, on the one device ANDROID_SERIAL
//                           names. Instrumentation switches pass through, e.g.
//                           -Pandroid.testInstrumentationRunnerArguments.shots=true
// ---------------------------------------------------------------------------------------------------------------------

/** Parses each script with Node without running it; Node is required in CI and only recommended locally. */
abstract class CheckWebAdminScripts : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val scripts: ConfigurableFileCollection
    @get:Input abstract val nodeRequired: Property<Boolean>
    @get:OutputFile abstract val report: RegularFileProperty
    @get:Inject abstract val exec: ExecOperations

    @TaskAction fun check() {
        val node = runCatching {
            exec.exec { commandLine("node", "--version"); isIgnoreExitValue = true; standardOutput = java.io.OutputStream.nullOutputStream() }.exitValue == 0
        }.getOrDefault(false)
        if (!node) {
            if (nodeRequired.get()) throw GradleException("Node is needed to check the web admin scripts")
            logger.warn("Node not found: web admin scripts were not checked")
            report.get().asFile.writeText("skipped: node not found\n")
            return
        }
        val files = scripts.files.sortedBy { it.name }
        files.forEach { file -> exec.exec { commandLine("node", "--check", file.absolutePath) } }
        report.get().asFile.writeText(files.joinToString("\n", postfix = "\n") { it.name })
    }
}

val checkWebAdminScripts = tasks.register<CheckWebAdminScripts>("checkWebAdminScripts") {
    group = "verification"
    description = "Syntax-checks the web admin's JavaScript with Node."
    scripts.from(fileTree("app/src/main/assets/webadmin") { include("**/*.js") })
    nodeRequired.set(providers.environmentVariable("CI").map { it == "true" }.orElse(false))
    report.set(layout.buildDirectory.file("reports/webadmin-scripts.txt"))
}

/**
 * Keeps the shipped code moving toward what a shared Kotlin Multiplatform core needs. Each rule counts, per file, the
 * non-comment lines that break it; config/code-rules-baseline.txt holds the counts from before the rule existed. The
 * check fails when a file's count goes above its baseline (a file not listed has a baseline of 0), so old code may stay
 * as it is but nothing new is added. After removing some, lock the lower counts in with
 * ./gradlew checkCodeRules -PupdateCodeRules and commit the baseline.
 */
abstract class CheckCodeRules : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sources: ConfigurableFileCollection
    @get:Internal abstract val root: DirectoryProperty
    @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) abstract val baselineInput: ConfigurableFileCollection
    @get:Internal abstract val baseline: RegularFileProperty
    @get:Input abstract val update: Property<Boolean>
    @get:OutputFile abstract val report: RegularFileProperty

    private class Rule(val name: String, val pathPrefixes: List<String>, val pattern: Regex, val instead: String)

    private val rules = listOf(
        Rule("domain-jvm-types", listOf("core/domain/"), Regex("""java\.time\.|java\.math\.|java\.util\.UUID|\bBigDecimal\b|\bUUID\b"""),
            "core:domain stays plain Kotlin: use the domain's own date, decimal and id types"),
        Rule("domain-android", listOf("core/domain/"), Regex("""\bandroid\."""), "core:domain must not use Android APIs"),
        Rule("support-sqlite", emptyList(), Regex("""SupportSQLite\w*|\.openHelper\b"""),
            "use Room DAOs, or SQLiteConnection in migrations"),
        Rule("http-url-connection", emptyList(), Regex("""\bHttpsURLConnection\b|\bHttpURLConnection\b"""), "use the Ktor client"),
        Rule("string-format", emptyList(), Regex("""String\.format\(|"\.format\("""), "use the shared formatters"),
        Rule("date-time-formatter", emptyList(), Regex("""\bDateTimeFormatter\b"""), "use the shared formatters"),
        Rule("hardcoded-text", listOf("app/", "feature/"), Regex("""\bText\(\s*"[A-Za-z]"""), "put the text in string resources"),
        Rule("system-time-zone", emptyList(),
            Regex("""\bZoneId\.systemDefault\(\)|\bClock\.systemDefaultZone\(\)|\bTimeZone\.getDefault\(\)|\b(LocalDate|LocalDateTime|LocalTime|YearMonth|ZonedDateTime)\.now\(\)"""),
            "use the injected ledger Clock for record dates/times, or the device zone helper for operation times"),
        Rule("web-system-time-zone", listOf("app/src/main/assets/webadmin/"),
            Regex("""\b(getFullYear|getMonth|getDate|getHours|setHours|getTimezoneOffset|toLocaleDateString|toLocaleTimeString|toLocaleString|toDateString)\s*\(|\bnew\s+Date\s*\([^,)]+,"""),
            "use the ledger time zone helpers in ui.js instead of browser-local Date APIs"),
    )

    @TaskAction fun check() {
        val rootDir = root.get().asFile
        val counts = sortedMapOf<String, Int>()
        sources.files.forEach { file ->
            val path = file.relativeTo(rootDir).invariantSeparatorsPath
            val lines = file.readLines().filterNot { line ->
                line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }
            }
            rules.filter { rule -> rule.pathPrefixes.isEmpty() || rule.pathPrefixes.any { path.startsWith(it) } }.forEach { rule ->
                val n = lines.count { rule.pattern.containsMatchIn(it) }
                if (n > 0) counts["${rule.name}\t$path"] = n
            }
        }
        val baselineFile = baseline.get().asFile
        if (update.get()) {
            baselineFile.writeText(BASELINE_HEADER + counts.entries.joinToString("") { (key, n) -> "$key\t$n\n" })
            report.get().asFile.writeText("baseline updated: ${counts.size} entries\n")
            return
        }
        val allowed = if (baselineFile.isFile) baselineFile.readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .associate { line -> line.substringBeforeLast('\t') to line.substringAfterLast('\t').toInt() } else emptyMap()
        val over = counts.filter { (key, n) -> n > (allowed[key] ?: 0) }
        val lower = allowed.count { (key, n) -> (counts[key] ?: 0) < n }
        if (lower > 0) logger.lifecycle("checkCodeRules: $lower baseline entries are now lower; run with -PupdateCodeRules to lock them in")
        report.get().asFile.writeText(counts.entries.joinToString("") { (key, n) -> "$key\t$n\n" })
        if (over.isNotEmpty()) {
            val byName = rules.associateBy { it.name }
            throw GradleException(over.entries.joinToString("\n", prefix = "New code breaks a cross-platform code rule:\n") { (key, n) ->
                val name = key.substringBefore('\t')
                "  ${key.substringAfter('\t')}: $name ${allowed[key] ?: 0} -> $n lines (${byName.getValue(name).instead})"
            })
        }
    }

    private companion object {
        const val BASELINE_HEADER = "# Per-file line counts from before each rule in checkCodeRules (root build.gradle.kts) existed.\n" +
            "# The check fails when a count goes up. Regenerate with ./gradlew checkCodeRules -PupdateCodeRules.\n"
    }
}

val checkCodeRules = tasks.register<CheckCodeRules>("checkCodeRules") {
    group = "verification"
    description = "Fails when shipped code adds a use that the cross-platform code rules forbid."
    root.set(layout.projectDirectory)
    sources.from(fileTree(".") {
        include("app/src/main/**/*.kt", "core/*/src/main/**/*.kt", "feature/*/src/main/**/*.kt",
            "app/src/main/assets/webadmin/*.js")
    })
    baseline.set(file("config/code-rules-baseline.txt"))
    baselineInput.from(baseline)
    update.set(providers.gradleProperty("updateCodeRules").map { it != "false" }.orElse(false))
    report.set(layout.buildDirectory.file("reports/code-rules.txt"))
}

val quickCheck = tasks.register("quickCheck") {
    group = "verification"
    description = "Build, JVM unit tests, lint, detekt, cross-platform code rules, device-test compilation and web admin " +
        "script check; what CI runs."
    dependsOn(checkWebAdminScripts, checkCodeRules)
}
/**
 * Every device-test run, through deviceTests or a module's own connected task, first needs ANDROID_SERIAL: those tasks
 * install and then uninstall the app on every attached device, so a phone plugged in next to the emulator must never
 * be one of them.
 */
val checkDeviceSerial = tasks.register("checkDeviceSerial") {
    val serial = providers.environmentVariable("ANDROID_SERIAL")
    doLast {
        if (serial.orNull.isNullOrBlank()) throw GradleException("Set ANDROID_SERIAL to the emulator to test on, e.g. emulator-5556")
    }
}
val deviceTests = tasks.register("deviceTests") {
    group = "verification"
    description = "Device tests on the device ANDROID_SERIAL names (refuses to run without it)."
}

subprojects {
    val project = this
    val hasDeviceTests = file("src/androidTest").isDirectory
    plugins.withId("com.android.application") { wire(project, android = true, hasDeviceTests) }
    plugins.withId("com.android.library") { wire(project, android = true, hasDeviceTests) }
    plugins.withId("org.jetbrains.kotlin.jvm") { wire(project, android = false, hasDeviceTests = false) }
    // Style and exception rules for new code: only the rules in config/detekt/detekt.yml run, and each module's
    // baseline holds what was there before them, so a finding is always something new.
    val modulePath = project.path
    pluginManager.apply("dev.detekt")
    extensions.configure<dev.detekt.gradle.extensions.DetektExtension> {
        buildUponDefaultConfig.set(false)
        config.setFrom(rootProject.file("config/detekt/detekt.yml"))
        baseline.set(rootProject.file("config/detekt/baseline/${modulePath.removePrefix(":").replace(':', '-')}.xml"))
        basePath.set(rootProject.layout.projectDirectory)
        parallel.set(true)
    }
    quickCheck.configure { dependsOn("$modulePath:detekt") }
}

fun wire(project: Project, android: Boolean, hasDeviceTests: Boolean) {
    val path = project.path
    quickCheck.configure {
        if (android) {
            dependsOn("$path:assembleDebug", "$path:testDebugUnitTest", "$path:lintDebug")
            if (hasDeviceTests) dependsOn("$path:compileDebugAndroidTestKotlin")
        } else dependsOn("$path:assemble", "$path:test")
    }
    if (hasDeviceTests) deviceTests.configure { dependsOn("$path:connectedDebugAndroidTest") }
    // Lint warnings fail the check as errors do (build/reports/lint-results-debug.html lists them). A deliberate case is
    // marked where it is, with the reason beside it. Test sources are left out: they are not shipped, and lint's Kotlin
    // analysis has crashed on some of them.
    if (android) project.extensions.getByType(com.android.build.api.dsl.CommonExtension::class.java).lint.apply {
        abortOnError = true
        warningsAsErrors = true
        ignoreTestSources = true
        // targetSdk and the dependency versions stay where they are on purpose; whether a newer one exists says nothing
        // about the code and changes from day to day.
        disable += setOf("OldTargetApi", "NewerVersionAvailable", "GradleDependency", "AndroidGradlePluginVersion")
    }
    if (android) project.tasks.matching { it.name.startsWith("connected") && it.name.endsWith("AndroidTest") }
        .configureEach { dependsOn(checkDeviceSerial) }
}
