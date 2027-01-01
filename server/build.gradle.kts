// Plugin classpath locking - see the root build.gradle.kts and `.claude/docs/dependency-reproducibility.md`.
buildscript {
    configurations.classpath {
        resolutionStrategy.activateDependencyLocking()
    }
    dependencies {
        constraints {
            // The Ktor Gradle plugin 3.6.0 constrains commons-lang3 to the open range [3.18.0,).
            // Hold it at 3.21.0, the version whose checksum is recorded in the verification
            // metadata, so a new upstream release cannot enter a cold resolution (Docker, a fresh
            // CI cache) and fail strict verification; move it deliberately.
            classpath("org.apache.commons:commons-lang3") {
                version { strictly("3.21.0") }
            }
            // Advisory floors for the same plugin's Jib/Shadow integrations (build-time only):
            // Jackson and plexus-utils. Literals, not the catalog: the buildscript
            // block is evaluated before `libs` exists. Keep jackson in step with the `jackson-bom`
            // catalog line. Floor policy: `.claude/docs/dependency-reproducibility.md`.
            classpath("com.fasterxml.jackson.core:jackson-databind:2.23.1")
            classpath("com.fasterxml.jackson.core:jackson-core:2.23.1")
            classpath("com.fasterxml.jackson.core:jackson-annotations:2.23")
            classpath("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.23.1")
            classpath("org.codehaus.plexus:plexus-utils:4.3.0")
            // log4j 2.25.1 carries MEDIUM advisories (below the scan's gate), cleared anyway so
            // the report starts at zero.
            classpath("org.apache.logging.log4j:log4j-core:2.26.1")
            classpath("org.apache.logging.log4j:log4j-api:2.26.1")
            // CVE-2026-102554 (Guava DoS during deserialization, fixed in 33.7.2): the plugin
            // pulls 32.1.2-jre. Keep in step with the `guava` catalog line.
            classpath("com.google.guava:guava:33.8.0-jre")
        }
    }
}

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(ktorLibs.plugins.ktor)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kover)
    alias(libs.plugins.detekt)
}


application {
    mainClass = "io.ktor.server.netty.EngineMain"
    // Footprint tuning for this small, I/O-bound, low-traffic service. Baked into the installDist
    // launcher (bin/server → the Docker image) and `:server:run`; `test` is unaffected. Measured
    // (in Lettuce, the same stack) on a 512 MiB Linux container: baseline G1 drifts ~345→410 MiB
    // RSS as it grows its heap; this config sits at a steady ~270 MiB — ~25% lower and
    // predictable. Startup is ~1.6 s either way; the win is memory, not startup.
    //   - UseSerialGC        : G1's concurrent threads + region metadata are pure overhead for a
    //                          small heap / few cores; SerialGC alone saved ~75 MiB here.
    //   - Xmx256m            : comfortable headroom: the one large in-memory structure is the schema
    //                          snapshot of a running import, which is bounded (`SchemaLimits`), and
    //                          one runs at a time (measured: `.claude/docs/security.md` "Heap layout").
    //   - TieredStopAtLevel=1: C1-only JIT — trims code-cache + C2-compiler memory (~50 MiB here).
    //                          Peak CPU-bound throughput is lower, which is irrelevant for an
    //                          I/O-bound tool; REMOVE this flag if the service ever runs hot.
    //   - ExitOnOutOfMemoryError: after one, nothing in the process can be trusted to still work; the
    //                          container is restarted and marks the import it was cut off in as failed.
    // Override per-deployment with the JAVA_OPTS / SERVER_OPTS env vars (the launcher appends both).
    applicationDefaultJvmArgs = listOf(
        "-XX:+UseSerialGC",
        "-Xmx256m",
        "-XX:TieredStopAtLevel=1",
        "-XX:+ExitOnOutOfMemoryError",
    )
}

// `:server:run` is development mode with blank keys: the ones it generates are kept in a git-ignored directory at the repository root,
// named by an absolute path so that Gradle's working directory does not matter, and outside build/ so that `clean` does not lose them
// (and with them every stored connection password). An exported LOCAL_KEYS_DIR wins.
tasks.named<JavaExec>("run") {
    val keys = providers.environmentVariable("LOCAL_KEYS_DIR")
        .orElse(rootProject.layout.projectDirectory.dir(".local/keys").asFile.absolutePath)
    environment("LOCAL_KEYS_DIR", keys.get())
}

kotlin {
    jvmToolchain(21)
}

kover {
    reports {
        verify {
            rule {
                // Line-coverage floor. A red gate with no code change means re-measure first.
                minBound(97)
                // Branch-coverage floor: kotlinx-serialization's synthetic branches in @Serializable data
                // classes keep it well under the line figure. NOTE: `check` runs only koverVerify —
                // run `:server:koverXmlReport` for fresh actuals.
                minBound(78, coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.BRANCH)
            }
        }
    }
}

tasks.named("check") {
    dependsOn(tasks.named("koverVerify"))
}

// Static analysis (plain rule sets only — no type resolution). Rule tuning lives in
// config/detekt/detekt.yml; the task rides `check`, so `build` gates on it.
detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
}
dependencies {
    implementation(project(":core"))
    implementation(ktorLibs.serialization.kotlinx.json)
    implementation(ktorLibs.server.auth)
    implementation(ktorLibs.server.auth.jwt)
    implementation(ktorLibs.server.autoHeadResponse)
    implementation(ktorLibs.server.bodyLimit)
    implementation(ktorLibs.server.cachingHeaders)
    implementation(ktorLibs.server.callId)
    implementation(ktorLibs.server.callLogging)
    implementation(ktorLibs.server.compression)
    implementation(ktorLibs.server.config.yaml)
    implementation(ktorLibs.server.contentNegotiation)
    implementation(ktorLibs.server.core)
    implementation(ktorLibs.server.cors)
    implementation(ktorLibs.server.csrf)
    implementation(ktorLibs.server.defaultHeaders)
    implementation(ktorLibs.server.forwardedHeader)
    implementation(ktorLibs.server.hsts)
    implementation(ktorLibs.server.httpRedirect)
    implementation(ktorLibs.server.metrics)
    implementation(ktorLibs.server.netty)
    implementation(ktorLibs.server.rateLimit)
    implementation(ktorLibs.server.resources)
    implementation(ktorLibs.server.statusPages)
    implementation(ktorLibs.server.swagger)
    implementation(libs.angus.mail)
    implementation(libs.bcrypt)
    implementation(libs.exposed.core)
    implementation(libs.exposed.r2dbc)
    implementation(libs.flyway.core)
    implementation(libs.flyway.database.postgresql)
    implementation(libs.logback.classic)
    implementation(libs.mcp.kotlin.sdk.server)
    // Pinned explicitly: the MCP SDK requests an older ktor-server-sse transitively (3.5.1 as of
    // SDK 0.15.0) — this keeps every Ktor artifact on the repo's 3.6.0 catalog line.
    implementation(ktorLibs.server.sse)
    implementation(libs.okhttp)
    implementation(libs.opentelemetry.logbackAppender)
    implementation(libs.mariadb)
    implementation(libs.postgresql)
    implementation(libs.r2dbc.pool)
    implementation(libs.r2dbc.postgresql)
    // Reactor alignment - see the `reactor-bom` comment in gradle/libs.versions.toml: the BOM pins
    // reactor-core/-pool/-netty to one release train (they carry different version numbers), so
    // these two declarations carry no version of their own.
    implementation(platform(libs.reactor.bom))
    implementation(libs.reactor.pool)
    // Netty alignment - see the `netty` comment in gradle/libs.versions.toml: the BOM floors every
    // io.netty module at one version, and reactor-netty (versioned by the Reactor BOM above) wins
    // over the driver's older transitive request (Gradle picks the highest). Guarded by
    // checkDependencyAlignment below.
    implementation(platform(libs.netty.bom))
    implementation(libs.reactor.netty.core)
    // Advisory floors - see the `jackson-bom`/`scram` comment in gradle/libs.versions.toml. Both
    // families arrive transitively only; the platform/constraints raise them to the fixed versions.
    implementation(platform(libs.jackson.bom))
    constraints {
        implementation(libs.scram.client) { because("CVE-2026-53712 (r2dbc-postgresql pulls 3.2)") }
        implementation(libs.scram.common) { because("CVE-2026-53712 (r2dbc-postgresql pulls 3.2)") }
        implementation(libs.guava) { because("CVE-2026-102554 (transitive 32.1.3-android / 33.6.0-jre)") }
    }

    testImplementation(kotlin("test"))
    testImplementation(ktorLibs.client.contentNegotiation)
    testImplementation(ktorLibs.server.testHost)
    testImplementation(libs.okhttp.tls)
    testImplementation(libs.swagger.request.validator.core)
    testImplementation(libs.testcontainers.postgresql)
}

// Every test-client interaction with /api/ is validated against the OpenAPI spec (see
// OpenApiConformance.kt). `-Dopenapi.conformance=warn|off` relaxes it for drift triage.
tasks.withType<Test> {
    systemProperty("openapi.conformance", System.getProperty("openapi.conformance", "fail"))
    // The image of the PostgreSQL that the tests start, for `PostgresTypesTest` against another version (`PostgresTestSupport.IMAGE`).
    System.getProperty("postgres.image")?.let { systemProperty("postgres.image", it) }
    // The flags of the server, for the tests that run a child JVM as the server runs (`PostgresHeapTest`).
    systemProperty("server.jvm.args", application.applicationDefaultJvmArgs.joinToString(" "))
    // The images of the MySQL and MariaDB containers, when a run asks for others (`.claude/docs/testing.md` "MySQL and MariaDB versions").
    for (property in listOf("mysql.image", "mariadb.image")) System.getProperty(property)?.let { systemProperty(property, it) }
    // The coverage report (`OpenApiCoverage`) is re-rendered from the raw hits of every JVM of every Test task; each task clears only
    // its own raw directory when it starts, so a rerun never keeps another run's hits.
    systemProperty("openapi.coverage.task", name)
    val rawHits = layout.buildDirectory.dir("reports/openapi-conformance/raw/$name")
    doFirst { delete(rawHits) }
}

/** The JUnit 4 category (a marker interface of the test sources) of the tests that measure the heap of the server in a child JVM. */
val HEAP_CATEGORY = "ch.nokillswit.HeapBudget"

// Parallel test JVMs: every fork owns its own PostgreSQL container (`PostgresTestSupport` is a per-JVM singleton), every port is
// ephemeral and every temp file is created fresh, so classes never share state across forks (`.claude/docs/testing.md` "Parallel test
// forks"). `-PtestForks=1` restores one JVM; a flake that only appears under forks is bisected with it first.
val testForks = providers.gradleProperty("testForks").map { it.toInt() }.orElse(2)

// For CI, which runs the suite as jobs side by side (`.claude/docs/testing.md` "Parts of the suite").
val testPart = providers.gradleProperty("testPart").orNull?.let { asked ->
    val (part, parts) = asked.split("/").map { it.toIntOrNull() ?: 0 }.also { require(it.size == 2) { "testPart is like 1/2, not $asked" } }
    require(part in 1..parts) { "testPart is like 1/2, not $asked" }
    part to parts
}
val coverageFrom = providers.gradleProperty("coverageFrom").orNull?.let { rootProject.file(it) }

tasks.named<Test>("test") {
    maxParallelForks = testForks.get().coerceAtLeast(1)
    // The matrix of server versions is its own task: eight containers in turn are too many for every build.
    exclude("**/MySqlVersionsTest*")
    // The tests that start a child JVM with the flags of the server and measure its heap take minutes each: they are `:server:heapTest`.
    useJUnit { excludeCategories(HEAP_CATEGORY) }
    // `-PtestPart=1/2`: the first half of the classes. Which part a class is in follows from its name alone, so every class is in
    // exactly one, a new one included; a nested class goes with the one around it.
    testPart?.let { (part, parts) ->
        inputs.property("testPart", "$part/$parts")
        exclude { !it.isDirectory && it.name.removeSuffix(".class").substringBefore('$').hashCode().mod(parts) != part - 1 }
    }
    // Where the parts ran somewhere else, nothing is tested here: their coverage is judged as one.
    enabled = coverageFrom == null
}

// The coverage that the parts of the suite left (`-PcoverageFrom=<directory>`, every `.ic` file below it), for `koverVerify` and the report.
coverageFrom?.let { directory ->
    val reports = fileTree(directory) { include("**/*.ic") }.files
    require(reports.isNotEmpty()) { "no coverage of a test run below $directory" }
    kover.reports.total { additionalBinaryReports.addAll(reports) }
}

// `MySqlVersionsTest` against every MySQL and MariaDB version still supported upstream, one container at a time (a second fork would
// start a second container of the matrix). A CI job of its own runs it; the Quality gate needs that job.
val versionTest = tasks.register<Test>("versionTest") {
    group = "verification"
    description = "Runs the connector against every supported MySQL and MariaDB version (needs Docker)."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter { includeTestsMatching("ch.nokillswit.MySqlVersionsTest") }
    maxParallelForks = 1
    shouldRunAfter(tasks.named("test"))
}

// The heap budget (`.claude/docs/security.md` "Heap layout"): only the tests of the category `HeapBudget`, one JVM at a time (each starts a child JVM
// with the 256 MiB of the server, which a second one beside it would starve), in CI as a job of its own (`.github/workflows/ci.yml`).
val heapTest by tasks.registering(Test::class) {
    description = "Runs the tests that measure the heap of the server in a child JVM."
    group = "verification"
    val main = tasks.named<Test>("test").get()
    testClassesDirs = main.testClassesDirs
    classpath = main.classpath
    maxParallelForks = 1
    useJUnit { includeCategories(HEAP_CATEGORY) }
    shouldRunAfter(main)
}

// Its coverage is of no use to the floors of `koverVerify`, which `check` runs: the task is for the versions, not for the lines.
kover {
    currentProject {
        instrumentation {
            disabledForTestTasks.add(versionTest.name)
            disabledForTestTasks.add(heapTest.name)
        }
    }
}

// Fails the build when a dependency FAMILY that must move as one resolves to several versions on
// the server runtime classpath. `platform()` only FLOORS a version, so a Ktor bump that needs Netty
// 4.2.19 would leave netty-resolver-dns & co. at the BOM's 4.2.17 - the mixed Netty set this guards
// against (see the `netty`/`reactor-bom`/`jackson-bom` notes in gradle/libs.versions.toml).
// Docker-free, rides `check` like detekt. Ported from Lettuce.
val checkDependencyAlignment = tasks.register("checkDependencyAlignment") {
    group = "verification"
    description = "Asserts one version per aligned dependency family (Reactor: the BOM's versions) on the server runtime classpath."
    val runtimeClasspath = configurations.runtimeClasspath
    doLast {
        val ids = runtimeClasspath.get().resolvedConfiguration.resolvedArtifacts.map { it.moduleVersion.id }
        // The Reactor modules are the exception to one-version-per-family (reactor-core 3.8.7 next
        // to reactor-pool 1.2.7 and reactor-netty 1.3.7 is ONE release train), so they are checked
        // against the Reactor BOM's own constraints instead - upstream's pairing table. Read off the
        // platform node of the resolution graph, so no extra artifact is fetched.
        val bomCoordinates = "io.projectreactor:reactor-bom"
        val bomNode = runtimeClasspath.get().incoming.resolutionResult.allComponents.singleOrNull {
            (it.id as? org.gradle.api.artifacts.component.ModuleComponentIdentifier)
                ?.let { id -> "${id.group}:${id.module}" == bomCoordinates } == true
        } ?: error("$bomCoordinates is not on the runtime classpath - is the Reactor check still needed?")
        val managed = bomNode.dependencies
            .filter { it.isConstraint }
            .mapNotNull { it.requested as? org.gradle.api.artifacts.component.ModuleComponentSelector }
            .associate { "${it.group}:${it.module}" to it.version }
        val reactorIds = ids.filter { it.group.startsWith("io.projectreactor") }
        check(reactorIds.isNotEmpty()) { "No io.projectreactor module on the runtime classpath - is the Reactor check still needed?" }
        val reactorDrift = reactorIds.mapNotNull { id ->
            when (val declared = managed["${id.group}:${id.name}"]) {
                null -> "${id.group}:${id.name}:${id.version} is not in reactor-bom"
                id.version -> null
                else -> "${id.group}:${id.name} resolved ${id.version}, reactor-bom declares $declared"
            }
        }
        if (reactorDrift.isEmpty()) {
            logger.lifecycle(
                "io.projectreactor aligned with reactor-bom ${libs.versions.reactor.bom.get()} (" +
                    reactorIds.joinToString { "${it.name} ${it.version}" } + ")",
            )
        }
        // family label -> (member predicate, version normalizer)
        val families = mapOf(
            "io.netty" to Pair({ g: String, _: String -> g == "io.netty" }, { v: String -> v }),
            // Jackson: jackson-annotations is released per MINOR only since 2.20 ("2.22", no patch
            // level) while core/databind/datatype carry patches ("2.22.3"), so one exact-version
            // family would always trip. Two checks instead: every module on the SAME major.minor
            // line (what breaks at runtime - a databind 2.21 over a core 2.22), and every module
            // except annotations on the SAME major.minor.patch (what the jackson-bom floors).
            "jackson (major.minor line)" to Pair(
                { g: String, _: String -> g.startsWith("com.fasterxml.jackson") },
                { v: String -> v.split('.').take(2).joinToString(".") },
            ),
            "jackson (patch, annotations excluded)" to Pair(
                { g: String, n: String -> g.startsWith("com.fasterxml.jackson") && n != "jackson-annotations" },
                { v: String -> v.split('.').take(3).joinToString(".") },
            ),
        )
        val drift = families.mapNotNull { (label, spec) ->
            val (member, normalize) = spec
            val versions = ids.filter { member(it.group, it.name) }.groupBy({ normalize(it.version) }, { it.name })
            if (versions.size == 1) {
                logger.lifecycle("$label aligned at ${versions.keys.single()} (${versions.values.single().size} modules)")
                null
            } else {
                "$label: " + versions.entries.joinToString("; ") { (v, names) -> "$v -> ${names.sorted()}" }
            }
        }
        check(drift.isEmpty() && reactorDrift.isEmpty()) {
            "Dependency families must resolve to ONE version each on the runtime classpath, and Reactor modules " +
                "to the reactor-bom's versions - " + (drift + reactorDrift).joinToString(" | ")
        }
    }
}
tasks.named("check") { dependsOn(checkDependencyAlignment) }
