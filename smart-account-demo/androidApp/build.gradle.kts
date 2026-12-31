plugins {
    id("com.android.application")
    kotlin("plugin.compose")
    id("org.jetbrains.compose")
}

android {
    namespace = "com.soneso.stellar.smartdemo.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.soneso.stellar.smartdemo.android"
        minSdk = 28 // Passkey support requires API 28+
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":smart-account-demo:shared"))
    implementation("androidx.activity:activity-compose:1.8.2")

    // Reown (WalletConnect v2) for external wallet connection via Freighter Mobile.
    // com.reown:android-core provides CoreClient (relay, pairing, metadata).
    // com.reown:sign provides SignClient (session proposal, request/response, delegates).
    // Reown 1.6.14 and later carry Kotlin 2.4 metadata and require compileSdk 37; this build
    // uses Kotlin 2.2.21 and compileSdk 35, so both artifacts stay on 1.6.12.
    implementation("com.reown:android-core:1.6.12")
    implementation("com.reown:sign:1.6.12")

    // Reown 1.6.12 brings library versions with published advisories into the app. Each
    // constraint raises one library to a patched release; remove it once Reown ships one itself.
    constraints {
        // Dependabot alerts 46, 53 to 56, 59, 69 to 75 and 77, fixed in 2.18.11, and
        // GHSA-wvjw-39xc-4jxc and GHSA-qfgh-52x5-cx93, fixed in 2.21.10; Reown brings 2.14.2
        // through web3j crypto.
        implementation("com.fasterxml.jackson.core:jackson-core:2.21.10")
        implementation("com.fasterxml.jackson.core:jackson-databind:2.21.10")
        // GHSA-fppq-m55h-c9hc and seven more, all fixed in 0.9.13; Reown sign brings 0.9.11.
        implementation("org.msgpack:msgpack-core:0.9.15")
        // GHSA-574f-3g2m-x479, GHSA-p93r-85wp-75v3, GHSA-c3fc-8qff-9hwx, GHSA-9pwp-9qqc-pr26 and
        // GHSA-qp49-qgx5-5m26; Reown brings 1.78.1. 1.87 is the version the SDK uses.
        implementation("org.bouncycastle:bcprov-jdk18on:1.87")
        // GHSA-269g-pwp5-87pp; Reown brings 4.12 through spongycastle prov.
        implementation("junit:junit:4.13.2")
    }
}
