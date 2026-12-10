buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        classpath("com.android.tools.build:gradle:9.5.1")
        // The plugins below bring library versions with published advisories onto the build
        // classpath. Each constraint raises one library to its newest patched release; remove it
        // once the plugin that pulls the library ships a patched version itself.
        constraints {
            // GHSA-xxph-c9ww-hj94; AGP 9.5.1 brings 33.4.0-jre.
            classpath("com.google.guava:guava:33.8.0-jre")
            // GHSA-j288-q9x7-2f5v; AGP 9.5.1 brings 3.16.0 through commons-compress.
            classpath("org.apache.commons:commons-lang3:3.22.0")
            // GHSA-3677-xxcr-wjqv; AGP 9.5.1 brings 0.9.5 through bundletool.
            classpath("org.bitbucket.b_c:jose4j:0.9.7")
            // GHSA-2363-cqg2-863c; AGP 9.5.1 brings 2.0.6 through jetifier-processor.
            classpath("org.jdom:jdom2:2.0.6.1")
            // GHSA-9pwp-9qqc-pr26 and GHSA-qp49-qgx5-5m26; AGP 9.5.1 brings 1.80.2.
            classpath("org.bouncycastle:bcprov-jdk18on:1.87")
            // GHSA-wg6q-6289-32hp; AGP 9.5.1 brings 1.80.2.
            classpath("org.bouncycastle:bcpkix-jdk18on:1.87")
            // No advisory: keeps the Bouncy Castle modules on one release.
            classpath("org.bouncycastle:bcutil-jdk18on:1.87")
            // GHSA-27j2-h3m2-8237; Kover 0.9.11 brings 2.3.32 through its coverage reporter.
            classpath("org.freemarker:freemarker:2.3.35")
        }
    }
}

plugins {
    kotlin("multiplatform") version "2.2.21" apply false
    kotlin("jvm") version "2.2.21" apply false
    kotlin("plugin.serialization") version "2.2.21" apply false
    kotlin("plugin.compose") version "2.2.21" apply false
    id("org.jetbrains.compose") version "1.9.3" apply false
    id("org.jetbrains.dokka") version "2.3.1" apply false
    id("org.jetbrains.kotlinx.kover") version "0.9.11" apply false
    id("io.github.gradle-nexus.publish-plugin") version "2.0.0"
}

allprojects {
    group = "com.soneso.stellar"
    version = "1.19.0"

    repositories {
        mavenLocal()  // For testing locally published artifacts
        google()
        mavenCentral()
    }

    // Android lint runs from the androidLintTool configuration, which resolves lint 32.5.1 and its
    // libraries apart from the build classpath. Each constraint raises one library to its newest
    // patched release; remove it once lint ships a patched version itself.
    configurations.matching { it.name == "androidLintTool" }.configureEach {
        listOf(
            // GHSA-xxph-c9ww-hj94; lint brings 33.4.0-jre.
            "com.google.guava:guava:33.8.0-jre",
            // GHSA-j288-q9x7-2f5v; lint brings 3.16.0 through commons-compress.
            "org.apache.commons:commons-lang3:3.22.0",
            // GHSA-7r82-7xv7-xcpj; lint brings 4.5.6 through httpmime.
            "org.apache.httpcomponents:httpclient:4.5.14",
            // GHSA-9pwp-9qqc-pr26 and GHSA-qp49-qgx5-5m26; lint brings 1.80.2.
            "org.bouncycastle:bcprov-jdk18on:1.87",
            // GHSA-wg6q-6289-32hp; lint brings 1.80.2.
            "org.bouncycastle:bcpkix-jdk18on:1.87",
            // No advisory: keeps the Bouncy Castle modules on one release.
            "org.bouncycastle:bcutil-jdk18on:1.87",
        ).forEach { this@allprojects.dependencies.constraints.add(name, it) }
    }
}

// Configure Nexus publishing for Maven Central via Central Portal
nexusPublishing {
    repositories {
        sonatype {
            // Use Central Portal OSSRH Staging API (OSSRH shut down June 30, 2025)
            nexusUrl.set(uri("https://ossrh-staging-api.central.sonatype.com/service/local/"))
            snapshotRepositoryUrl.set(uri("https://central.sonatype.com/repository/maven-snapshots/"))
            username.set(project.findProperty("ossrhUsername") as String? ?: System.getenv("OSSRH_USERNAME"))
            password.set(project.findProperty("ossrhPassword") as String? ?: System.getenv("OSSRH_PASSWORD"))
        }
    }
}
