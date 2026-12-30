plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.dokka")
    id("org.jetbrains.kotlinx.kover")
    id("maven-publish")
    id("signing")
}

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
        testRuns["test"].executionTask.configure {
            useJUnitPlatform()

            // Exclude integration tests in CI (they require network access to Stellar Testnet)
            // CI passes -PexcludeIntegrationTests; local/IDE runs include them by default
            if (project.hasProperty("excludeIntegrationTests")) {
                exclude("**/integrationTests/**")
            }

            // Configure system properties for tests
            systemProperty("javax.net.ssl.trustStore", System.getProperty("javax.net.ssl.trustStore", ""))
            systemProperty("javax.net.ssl.trustStorePassword", System.getProperty("javax.net.ssl.trustStorePassword", ""))

            // Enable TLS debugging if needed (uncomment for troubleshooting)
            // systemProperty("javax.net.debug", "ssl,handshake")
        }
    }

    // Android target
    android {
        namespace = "com.soneso.stellar.sdk"
        compileSdk = 35
        minSdk = 24
        // Apps compile against API 34 or later, the floor the androidx dependencies of
        // androidMain already set. Without this value AGP sets the floor to compileSdk.
        aarMetadata {
            minCompileSdk = 34
        }
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
        withHostTest {
            // Credential Manager constructors call android.os.Bundle, whose android.jar stubs
            // throw by default. With this flag they return null, 0 or false, and a Bundle keeps
            // no values.
            isReturnDefaultValues = true
        }
    }

    // JS target (Browser and Node.js)
    js(IR) {
        browser {
            testTask {
                useKarma {
                    useChromeHeadless()
                    // Use our custom karma config
                    useConfigDirectory(project.projectDir)
                }
            }
        }
        nodejs {
            testTask {
                useMocha {
                    // A live test ends at the limit it names. Mocha has to wait longer than the longest one, the
                    // 90 minutes of the tests that wait for the indexer.
                    timeout = if (project.hasProperty("excludeIntegrationTests")) "600s" else "6000s"
                }
            }
        }
        compilations["test"].defaultSourceSet {
            resources.srcDir("src/jsTest/resources")
        }
        // Generate both library (for consumption) and executable (for tests)
        binaries.library()
        binaries.executable()
    }

    // Exclude integration tests from JS and Native test tasks in CI
    // CI passes -PexcludeIntegrationTests; local/IDE runs include them by default
    if (project.hasProperty("excludeIntegrationTests")) {
        tasks.withType<org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest> {
            filter.excludeTestsMatching("com.soneso.stellar.sdk.integrationTests.*")
        }
        tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest> {
            filter.excludeTestsMatching("com.soneso.stellar.sdk.integrationTests.*")
        }
    }

    // Pass project directory to native tests so they can find test resources.
    // iOS simulator runs from a different CWD (CoreSimulator sandbox), so relative paths fail.
    // SIMCTL_CHILD_ prefix makes simctl forward the env var to the spawned process.
    tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest> {
        environment("PROJECT_DIR", project.projectDir.absolutePath)
        environment("SIMCTL_CHILD_PROJECT_DIR", project.projectDir.absolutePath)
    }

    // Configure NODE_PATH for test environment
    tasks.withType<org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest> {
        if (name == "jsNodeTest") {
            // Set NODE_PATH to include the build/js/node_modules directory
            val nodePath = project.rootProject.projectDir.resolve("build/js/node_modules").absolutePath
            environment("NODE_PATH", nodePath)
        }
    }

    // Configure JS test resource processing
    tasks.named("jsTestProcessResources") {
        (this as ProcessResources).duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }

    // Fix Gradle 9.0.0 task dependency validation for JS binary compilation
    // When both library() and executable() binaries are configured, we need explicit dependencies
    // to avoid implicit dependency warnings between the compile sync and distribution tasks
    tasks.named("jsBrowserProductionLibraryDistribution") {
        dependsOn("jsProductionExecutableCompileSync")
    }
    tasks.named("jsNodeProductionLibraryDistribution") {
        dependsOn("jsProductionExecutableCompileSync")
    }
    tasks.named("jsBrowserProductionWebpack") {
        dependsOn("jsProductionLibraryCompileSync")
    }


    // iOS targets
    val iosX64 = iosX64()
    val iosArm64 = iosArm64()
    val iosSimulatorArm64 = iosSimulatorArm64()

    // Skip iosX64 tests - libsodium.a only has ARM64, not x86_64
    // x86_64 simulators are rare now with Apple Silicon
    tasks.matching { it.name.contains("iosX64Test") }.configureEach {
        enabled = false
    }

    // macOS targets (useful for development)
    macosX64()
    macosArm64()

    // iOS Framework configuration for Xcode
    listOf(
        iosX64,
        iosArm64,
        iosSimulatorArm64
    ).forEach { iosTarget ->
        iosTarget.binaries.framework {
            baseName = "stellar_sdk"
            isStatic = true
            // Force load libsodium
            linkerOpts += "-Wl,-all_load"
        }
    }

    // Configure C interop for libsodium
    val libsodiumIosDir = project.projectDir.resolve("native-libs/libsodium-ios")
    targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().configureEach {
        compilations.getByName("main") {
            cinterops {
                create("libsodium") {
                    defFile(project.file("src/nativeInterop/cinterop/libsodium.def"))
                    // iOS targets: pass include path for header resolution
                    if (konanTarget.family == org.jetbrains.kotlin.konan.target.Family.IOS) {
                        compilerOpts("-I${libsodiumIosDir.resolve("include")}")
                    }
                }
            }
        }
        // iOS targets: set linker opts on ALL binaries (framework, test, executable)
        // Note: cinterop's linkerOpts() is silently ignored — linker opts must go here
        if (konanTarget.family == org.jetbrains.kotlin.konan.target.Family.IOS) {
            binaries.all {
                if (konanTarget == org.jetbrains.kotlin.konan.target.KonanTarget.IOS_SIMULATOR_ARM64) {
                    linkerOpts("-Wl,-force_load,${libsodiumIosDir.resolve("lib/libsodium.a")}")
                } else {
                    linkerOpts("${libsodiumIosDir.resolve("lib/libsodium.a")}")
                }
            }
        }
    }

    sourceSets {
        val commonMain = getByName("commonMain") {
            dependencies {
                // JSON tree types for multiplatform. Exposed via `api` because the SDK's
                // public surface (the XDR-JSON methods on every generated XDR type) takes
                // and returns kotlinx.serialization.json.JsonElement.
                api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
                implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.7.1")
                implementation("io.ktor:ktor-client-core:3.3.3")
                implementation("io.ktor:ktor-client-content-negotiation:3.3.3")
                implementation("io.ktor:ktor-serialization-kotlinx-json:3.3.3")
                // BigInteger support for multiplatform. Exposed via `api` because the
                // SDK's public surface (e.g. Scv.toInt128) and generated contract bindings
                // return com.ionspin.kotlin.bignum.integer.BigInteger.
                api("com.ionspin.kotlin:bignum:0.3.10")
            }
        }

        val commonTest = getByName("commonTest") {
            dependencies {
                implementation(kotlin("test"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
                implementation("io.ktor:ktor-client-mock:3.3.3")
            }
        }

        val jvmMain = getByName("jvmMain") {
            dependencies {
                implementation("io.ktor:ktor-client-cio:3.3.3")
                implementation("org.bouncycastle:bcprov-jdk18on:1.85.2")
            }
        }

        val jvmTest = getByName("jvmTest") {
            dependencies {
                implementation(kotlin("test-junit5"))
                implementation("org.junit.jupiter:junit-jupiter:6.1.3")
                // Add SLF4J implementation to fix logging warnings
                implementation("org.slf4j:slf4j-simple:2.0.20")
                // Reference implementation the base32 codec is compared against in tests only.
                implementation("commons-codec:commons-codec:1.16.1")
            }
        }

        // Android source set: inherits all JVM platform code (BouncyCastle crypto, etc.)
        // and adds Android-specific APIs (Credential Manager for WebAuthn passkeys).
        // The dependsOn(jvmMain) ensures the JVM actual declarations are used for Android compilation.
        getByName("androidMain") {
            dependsOn(jvmMain)
            dependencies {
                // Android Credential Manager API for WebAuthn/passkey support
                implementation("androidx.credentials:credentials:1.3.0")
                implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
                // Encrypted SharedPreferences for secure credential/session storage
                implementation("androidx.security:security-crypto:1.1.0")
            }
        }

        // Android host tests compile against the JVM actual declarations, matching the
        // dependsOn(jvmMain) above. Without it the Android host test compilation sees the
        // common expect declarations with no actuals and fails to resolve them.
        getByName("androidHostTest") {
            dependsOn(jvmTest)
            dependencies {
                // 1.6.0 lacks the default-argument constructor that 1.3.0 and 1.5.0 have; the host
                // tests run against it, with a real org.json.
                runtimeOnly("androidx.credentials:credentials:1.6.0")
                runtimeOnly("org.json:json:20260814")
            }
        }

        getByName("jsMain") {
            dependencies {
                implementation("io.ktor:ktor-client-js:3.3.3")
                // Use libsodium-wrappers-sumo instead of standard build
                // The sumo build includes all functions including crypto_hash_sha256
                // which is needed for SHA-256 hashing (used in contract deployment)
                implementation(npm("libsodium-wrappers-sumo", "0.7.13"))
            }
        }

        getByName("jsTest") {
            dependencies {
                implementation(kotlin("test-js"))
            }
        }

        val nativeMain = create("nativeMain") {
            dependsOn(commonMain)

            // Using libsodium for all native platforms
            kotlin.srcDir("src/nativeMain/kotlin")
        }

        val nativeTest = create("nativeTest") {
            dependsOn(commonTest)
            kotlin.srcDir("src/nativeTest/kotlin")
        }

        val iosMain = create("iosMain") {
            dependsOn(nativeMain)
            dependencies {
                implementation("io.ktor:ktor-client-darwin:3.3.3")
            }
        }

        val iosTest = create("iosTest") {
            dependsOn(nativeTest)
        }

        // Configure iOS targets to use shared source sets
        getByName("iosX64Main") { dependsOn(iosMain) }
        getByName("iosArm64Main") { dependsOn(iosMain) }
        getByName("iosSimulatorArm64Main") { dependsOn(iosMain) }

        getByName("iosX64Test") { dependsOn(iosTest) }
        getByName("iosArm64Test") { dependsOn(iosTest) }
        getByName("iosSimulatorArm64Test") { dependsOn(iosTest) }

        // macOS source sets
        val macosMain = create("macosMain") {
            dependsOn(nativeMain)
            dependencies {
                implementation("io.ktor:ktor-client-darwin:3.3.3")
            }
        }

        val macosTest = create("macosTest") {
            dependsOn(nativeTest)
        }

        getByName("macosX64Main") { dependsOn(macosMain) }
        getByName("macosArm64Main") { dependsOn(macosMain) }

        getByName("macosX64Test") { dependsOn(macosTest) }
        getByName("macosArm64Test") { dependsOn(macosTest) }
    }
}

// The Android host test compilation includes the JVM test source set, whose framework is
// JUnit 5. Selecting the same framework here keeps one kotlin-test implementation on the
// host test classpaths; the JUnit 4 runner the task defaults to would bring a second one, and
// the two collide on the capability they share.
val androidHostTestTaskName = "testAndroidHostTest"
tasks.withType<Test>().named { it == androidHostTestTaskName }.configureEach {
    useJUnitPlatform()

    // The task runs the common test source set, so the property that keeps the network-bound
    // tests out of the other targets has to reach it too.
    if (project.hasProperty("excludeIntegrationTests")) {
        exclude("**/integrationTests/**")
    }
}

// The Android plugin registers the host test task after this script has run, so the block above
// selects it by name lazily. A renamed task would leave both settings unapplied and let the
// integration tests run against testnet; the configuration fails instead.
afterEvaluate {
    tasks.named<Test>(androidHostTestTaskName)
}

// Kover Code Coverage Configuration
// Use a custom "jvm" variant so Kover only instruments and runs JVM tests.
// Without this, Kover also compiles Android test targets which require
// platform-specific expect/actual declarations and Android SDK dependencies.
kover {
    currentProject {
        createVariant("jvmOnly") {
            add("jvm", optional = true)
        }
    }
    reports {
        // Filter out integration test classes from coverage reports
        filters {
            excludes {
                packages("com.soneso.stellar.sdk.integrationTests")
            }
        }
    }
}

// Test Namespace Guard
//
// Every test source file must declare one of the allowed test packages. A test that
// lands in the production namespace escapes the `integrationTests` execution filters
// applied to the JVM/JS/Native test tasks, so it would run in CI regardless of
// -PexcludeIntegrationTests. The guard also keeps test placement consistent:
// unitTests/ and integrationTests/ mirror the commonMain package tree, while
// `util` (TestResourceUtil expect/actual) and `contract.bindings` (generated
// fixtures, regeneration restores the package) are the two documented exceptions.
val allowedTestPackagePrefixes = listOf(
    "com.soneso.stellar.sdk.unitTests",
    "com.soneso.stellar.sdk.integrationTests",
    "com.soneso.stellar.sdk.util",
    "com.soneso.stellar.sdk.contract.bindings"
)

val testSourceDirs = kotlin.sourceSets
    .filter { it.name.endsWith("Test") }
    .flatMap { it.kotlin.srcDirs }
    .distinct()

val verifyTestNamespaces = tasks.register("verifyTestNamespaces") {
    group = "verification"
    description = "Fails when a test source file declares a package outside the allowed test namespaces."

    val sourceDirs = testSourceDirs
    val allowedPrefixes = allowedTestPackagePrefixes
    val reportRoot = project.rootDir
    inputs.files(files(sourceDirs)).withPropertyName("testSources").ignoreEmptyDirectories()

    doLast {
        val packageRegex = Regex("""^\s*package\s+([\w.]+)""", RegexOption.MULTILINE)
        val violations = linkedSetOf<String>()

        sourceDirs.filter { it.isDirectory }.forEach { dir ->
            dir.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { file ->
                    val declared = packageRegex.find(file.readText())?.groupValues?.get(1)
                    val allowed = declared != null && allowedPrefixes.any {
                        declared == it || declared.startsWith("$it.")
                    }
                    if (!allowed) {
                        val path = file.relativeTo(reportRoot).invariantSeparatorsPath
                        violations += "$path -> ${declared ?: "no package declaration"}"
                    }
                }
        }

        if (violations.isNotEmpty()) {
            throw GradleException(
                buildString {
                    appendLine("Test sources declare packages outside the allowed test namespaces:")
                    violations.sorted().forEach { appendLine("  $it") }
                    appendLine()
                    appendLine("Allowed package prefixes:")
                    allowedPrefixes.forEach { appendLine("  $it") }
                }
            )
        }
    }
}

// Runtime Classpath Guard
//
// Android below API 28 ships its own Apache Commons Codec in the boot class path, and those
// classes take precedence over the ones an app bundles, so a Commons Codec on the SDK's runtime
// classpath would run against the older system copy. The guard fails when commons-codec resolves
// on the runtime classpath of the JVM target or of the Android library, whether this build
// declares it or another library brings it in. jvmTest depends on the guard, so every run of the
// JVM tests, the CI jobs included, runs it first.
val guardedRuntimeClasspaths = listOf("jvmRuntimeClasspath", "androidRuntimeClasspath")
val commonsCodecModule = "commons-codec:commons-codec"

val verifyNoRuntimeCommonsCodec = tasks.register("verifyNoRuntimeCommonsCodec") {
    group = "verification"
    description = "Fails when commons-codec resolves on the runtime classpath of the JVM target or the Android library."

    val roots = guardedRuntimeClasspaths.map { name ->
        name to configurations.named(name).flatMap { it.incoming.resolutionResult.rootComponent }
    }
    val forbiddenModule = commonsCodecModule

    doLast {
        val violations = roots.flatMap { (configuration, root) ->
            val visited = mutableSetOf<org.gradle.api.artifacts.component.ComponentIdentifier>()
            val pending = ArrayDeque(listOf(root.get()))
            val found = mutableListOf<String>()
            while (pending.isNotEmpty()) {
                val component = pending.removeFirst()
                if (!visited.add(component.id)) continue
                val module = component.moduleVersion
                if (module != null && "${module.group}:${module.name}" == forbiddenModule) {
                    found += "$forbiddenModule:${module.version} resolves on $configuration"
                }
                component.dependencies
                    .filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()
                    .filter { !it.isConstraint }
                    .forEach { pending += it.selected }
            }
            found
        }

        if (violations.isNotEmpty()) {
            throw GradleException(
                violations.joinToString("\n") {
                    "$it: Android below API 28 ships its own Apache Commons Codec in the boot " +
                        "class path, which shadows a bundled one."
                }
            )
        }
    }
}

tasks.named("check") {
    dependsOn(verifyTestNamespaces, verifyNoRuntimeCommonsCodec)
}

tasks.named("jvmTest") {
    dependsOn(verifyNoRuntimeCommonsCodec)
}

// Dokka 2.x generates docs from shared source sets without requiring native compilation
// No special configuration needed for cross-compilation on CI

// Package-level documentation. The generated XDR types carry no per-member KDoc, so the
// contract their encode/decode and XDR-JSON members share is stated once at the package
// level instead of on ~1,700 generated members. Attached to commonMain only: the packages
// documented here are declared there, and attaching to every source set would document the
// same package repeatedly.
dokka {
    dokkaSourceSets.named("commonMain") {
        includes.from("dokka/packages.md")
    }
}

// Maven Central requires a -javadoc.jar to exist but does not validate its
// contents, so the published jar is intentionally empty. The full Dokka HTML
// (~30 MB per publication) is redundant on Maven Central: the API docs ship to
// GitHub Pages via the pages.yml workflow, and IDEs use the sources jar. This
// keeps the per-release size under the Maven Central free threshold.
// dokkaGeneratePublicationHtml still exists for the GitHub Pages site.
tasks.register<Jar>("javadocJar") {
    archiveClassifier.set("javadoc")
}

// Maven Publishing Configuration
publishing {
    publications.withType<MavenPublication> {
        // Add javadoc JAR to all publications
        artifact(tasks.named("javadocJar"))

        // Configure POM for all publications (KMP creates multiple publications automatically)
        pom {
            name.set("Stellar SDK for Kotlin Multiplatform")
            description.set("Kotlin Multiplatform Stellar SDK")
            url.set("https://github.com/Soneso/kmp-stellar-sdk")

            licenses {
                license {
                    name.set("The Apache License, Version 2.0")
                    url.set("https://github.com/Soneso/kmp-stellar-sdk/blob/main/LICENSE")
                    distribution.set("https://github.com/Soneso/kmp-stellar-sdk/blob/main/LICENSE")
                }
            }

            developers {
                developer {
                    id.set("soneso")
                    name.set("Soneso")
                    email.set("info@soneso.com")
                    organization.set("Soneso")
                    organizationUrl.set("https://github.com/Soneso")
                }
            }

            scm {
                url.set("https://github.com/Soneso/kmp-stellar-sdk")
                connection.set("scm:git:https://github.com/Soneso/kmp-stellar-sdk.git")
                developerConnection.set("scm:git:ssh://git@github.com/Soneso/kmp-stellar-sdk.git")
            }
        }
    }

    repositories {
        maven {
            name = "OSSRH"
            // Updated to use Central Portal OSSRH Staging API (OSSRH shut down June 30, 2025)
            url = uri("https://ossrh-staging-api.central.sonatype.com/service/local/staging/deploy/maven2/")
            credentials {
                username = project.findProperty("ossrhUsername") as String? ?: System.getenv("OSSRH_USERNAME")
                password = project.findProperty("ossrhPassword") as String? ?: System.getenv("OSSRH_PASSWORD")
            }
        }
    }
}

// Signing Configuration
signing {
    // Only require signing when publishing to Maven Central (not for local builds/tests)
    val publishTasks = listOf("publishAllPublicationsToOSSRHRepository", "publishToOSSRH", "publishToSonatype", "Sonatype")
    isRequired = gradle.startParameter.taskNames.any { taskName ->
        publishTasks.any { taskName.contains(it) }
    }

    // Use GPG command-line tool for signing
    // This works with both Ed25519 and RSA keys
    // Signing will only be attempted if isRequired is true
    if (isRequired) {
        useGpgCmd()
        sign(publishing.publications)
    }
}

// Fix Gradle 9.0.0 task dependency validation
// All signing tasks share the javadocJar, so they must run sequentially
afterEvaluate {
    val signTasks = tasks.matching { it.name.startsWith("sign") && it.name.endsWith("Publication") }
    val publishTasks = tasks.matching {
        it.name.startsWith("publish") &&
        (it.name.endsWith("PublicationToOSSRHRepository") || it.name.endsWith("PublicationToSonatypeRepository"))
    }

    // Make all publish tasks depend on all sign tasks
    publishTasks.configureEach {
        signTasks.forEach { signTask ->
            mustRunAfter(signTask)
        }
    }
}
