plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.kover)
    // Maven Central (Central Portal) publishing. Configured entirely by the POM_* /
    // SONATYPE_HOST / RELEASE_SIGNING_ENABLED properties in gradle.properties + this
    // module's gradle.properties; auto-wires the KMP + per-target publications.
    alias(libs.plugins.vanniktech.maven.publish)
}

kotlin {
    jvmToolchain(libs.versions.jvm.toolchain.get().toInt())

    // Client targets are Android, iOS and macOS; JVM is kept for fast tests of the
    // session/transport layers (which are BLE-agnostic). Each target supplies its own
    // Ktor engine for the default HttpClient (see WebSocketClient.<platform>.kt).
    jvm()
    // AGP 9 KMP library DSL (replaces androidTarget {} + the top-level android {} block).
    android {
        namespace = "dev.warsha.remoteble.client"
        compileSdk = libs.versions.android.compile.get().toInt()
        minSdk = libs.versions.android.min.get().toInt()
        aarMetadata {
            minCompileSdk = libs.versions.android.minCompile.get().toInt()
        }
        // The OkHttp pinned client is Android-only, so its end-to-end test runs as a host test.
        withHostTest {}
    }
    // iosArm64 (device) + iosSimulatorArm64 (Apple Silicon simulator). No iosX64 (Intel-Mac
    // simulator): matches :protocol and the rest of the repo, and trims ~24 files per release off the
    // Central Portal monthly file-count quota (see ai-context/maven-central-publish-footprint notes).
    iosArm64()
    iosSimulatorArm64()
    // A native macOS client (Apple Silicon). Every Apple actual lives in appleMain: CoreBluetooth,
    // NSURLSession and Kable's Apple identifier are the same on both platforms. No macosX64, for
    // the same quota reason as iosX64.
    macosArm64()

    // jsseMain: the OkHttp clients and the pinning trust manager, shared by the JVM and Android,
    // which both trust through JSSE. The Android target comes from the AGP KMP library plugin,
    // which `withAndroidTarget()` does not match, so it is selected by platform type instead.
    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            group("jsse") {
                withJvm()
                withCompilations { it.target.platformType == org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.androidJvm }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":protocol"))
            api(project(":log"))
            // `api`, because the public API names their types: CoroutineScope, Flow and StateFlow
            // throughout, and HttpClient in every client factory and the transport's constructor.
            // As `implementation` the POM scoped them `runtime`, and a consumer calling
            // defaultWebSocketHttpClient() failed to compile with "Cannot access class
            // io.ktor.client.HttpClient". Coroutines only compiled by arriving through Kable.
            api(libs.kotlinx.coroutines.core)
            // WebSocket transport. The HttpClient engine is supplied per-platform via
            // the `defaultWebSocketHttpClient()` expect/actual.
            api(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
            // Kable: RemotePeripheral implements its Peripheral interface, so the
            // types are part of this module's public API (hence `api`).
            api(libs.kable.core)
            // Koin: an optional composition-root module (see client/di/ClientModule.kt).
            // `api` because remoteBleClientModule() returns a Koin `Module` that consumers
            // compose into their own startKoin {}; the library internals stay on
            // constructor injection and never reference Koin.
            api(libs.koin.core)
        }
        // OkHttp on the JVM too, not Ktor CIO: CIO's TLS client corrupts its buffers under ordinary
        // use, failing about one fresh wss:// connection in 150 with NullPointerExceptions and
        // negative array lengths inside kotlinx-io (Ktor 3.5.1 and 3.6.0 alike). Plain ws:// over
        // CIO is unaffected, which is why cioWebSocketHttpClient() remains on Android.
        getByName("jsseMain").dependencies {
            implementation(libs.ktor.client.okhttp)
        }
        androidMain.dependencies {
            // Backs cioWebSocketHttpClient(): plain sockets for `ws://` agents, outside the
            // cleartext policy OkHttp enforces.
            implementation(libs.ktor.client.cio)
        }
        appleMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        // The end-to-end session tests wire the client against the agent's FakeAgent
        // over an in-memory transport. This is a test-only dependency — production
        // :client-sdk never depends on :agent. The agent is JVM-only, so these tests
        // (and the JVM HttpClient helper) live on the JVM target.
        jvmTest.dependencies {
            implementation(project(":agent"))
            // CleartextRefusalTest drives a CIO client directly; the pinned-client regression
            // test compares against it.
            implementation(libs.ktor.client.cio)
            // A small closing WebSocket server verifies that the SDK observes Ktor's actual
            // session close reason, rather than relying on a synthetic transport state.
            implementation(libs.ktor.server.core)
            implementation(libs.ktor.server.cio)
            implementation(libs.ktor.server.websockets)
            // Verifies the Koin graph resolves (ClientKoinTest); no network/radio.
            implementation(libs.koin.test)
        }
        // The Darwin client against a real agent. :agent-core, unlike :agent, builds for macOS.
        appleTest.dependencies {
            implementation(project(":agent-core"))
        }
        // The OkHttp pinned client against a real agent behind its JSSE front, on the host JVM.
        getByName("androidHostTest").dependencies {
            implementation(project(":agent"))
            implementation(libs.okhttp.tls)
        }
    }
}

// The rapid-session-churn harness reproduces an intermittent race (issue #12, fixed 2026-11-02 by
// the duplicate-session handover grace) that only a loaded two-core runner hits, so one pass in a
// push build proves little and a failure there would be read as this change's fault. It has its
// own CI job (`Rapid session churn`, dispatch/schedule only, looped), and gating that job alone
// proved insufficient: `conformanceTest` depends on `:client-sdk:jvmTest`, so the harness still ran
// on every push and duly failed a release candidate on 2026-08-18.
//
// Opt in with `-Premoteble.churnHarness=true`, which is what that job passes.
tasks.named<Test>("jvmTest") {
    if (!providers.gradleProperty("remoteble.churnHarness").isPresent) {
        filter {
            excludeTestsMatching("*RapidSessionChurnTest")
            // The exclusion must not make an otherwise-empty filter fail the task when a caller
            // runs `--tests` for something else in this module.
            isFailOnNoMatchingTests = false
        }
    }
}

// iOS test binaries only link under a full Xcode toolchain, not the bare Command Line
// Tools. Run them when Xcode is active (DEVELOPER_DIR set, or `xcode-select -p` points
// inside an Xcode.app); otherwise skip so a CLT-only `./gradlew build` still succeeds
// (the klibs still compile, and the shared logic is covered by the JVM suite). Probe only
// on macOS: `xcode-select` doesn't exist on Linux/Windows CI hosts, where invoking it fails
// process *startup* (not just with a non-zero exit) — and the iOS test tasks are already
// host-disabled by Kotlin there, so there's nothing to skip.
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
        tasks.matching { it.name.contains("Test") && it.name.contains("ios", ignoreCase = true) }
            .configureEach { enabled = false }
    }
}
