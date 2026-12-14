plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.kover)
    // Maven Central (Central Portal) publishing, configured like :protocol by the POM_* properties in
    // the root and this module's gradle.properties.
    alias(libs.plugins.vanniktech.maven.publish)
}

// The radio-independent half of the agent: the WebSocket server, the op handler, leases, handle
// translation, write policy and scan arbitration, all driven through [BleBackend]. It has no Kable,
// no DI container and no UI, so it builds for every target the protocol does — macOS included — and
// another process can host a RemoteBLE endpoint over a backend of its own. :agent adds the Kable
// radio backend and the CLI and phone composition roots on top of it.
kotlin {
    jvmToolchain(libs.versions.jvm.toolchain.get().toInt())

    jvm()
    android {
        namespace = "dev.warsha.remoteble.agent.core"
        compileSdk = libs.versions.android.compile.get().toInt()
        minSdk = libs.versions.android.min.get().toInt()
        aarMetadata {
            minCompileSdk = libs.versions.android.minCompile.get().toInt()
        }
        // The commonTest suite (BleAgentTest and the rest) ran as Android host tests when it lived in
        // :agent; keep running it there.
        withHostTest {}
    }
    // The same Apple targets as :protocol and :log, for the same Central Portal quota reason (no x64).
    iosArm64()
    iosSimulatorArm64()
    macosArm64()

    sourceSets {
        all {
            languageSettings.optIn("dev.warsha.remoteble.agent.InternalRemoteBleAgentApi")
        }
        commonMain.dependencies {
            api(project(":protocol"))
            implementation(project(":log"))
            api(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            api(libs.ktor.server.core)
            implementation(libs.ktor.server.cio)
            implementation(libs.ktor.server.websockets)
            implementation(libs.atomicfu)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

// Apple test binaries only link under a full Xcode toolchain, not the bare Command Line Tools. Run
// them when Xcode is active, as :protocol does; otherwise skip them so a CLT-only build still passes
// (the klibs still compile, and the JVM suite covers the shared logic). macosArm64Test matters here:
// the module exists partly so a macOS process can embed the agent.
val isMacOsHost = providers.systemProperty("os.name")
    .map { it.startsWith("Mac") }.getOrElse(false)
if (isMacOsHost) {
    val activeDeveloperDir = providers.environmentVariable("DEVELOPER_DIR").orElse(
        providers.exec {
            commandLine("xcode-select", "-p")
            isIgnoreExitValue = true
        }.standardOutput.asText.map(String::trim),
    )
    if (!activeDeveloperDir.map { it.contains("Xcode") }.getOrElse(false)) {
        tasks.matching {
            it.name.contains("Test") &&
                (it.name.contains("ios", ignoreCase = true) || it.name.contains("macos", ignoreCase = true))
        }.configureEach { enabled = false }
    }
}
