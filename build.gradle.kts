import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktor)
    application
}

group = "relayarr"
// Relayarr's own version, in its jar (relayarr.properties) and its bundle's bundle.info. A release's build passes its
// code (`-Prelayarr.code=<n>`, the count of main's commits: it only grows), and is version 0.1.<n>; any other build is
// 0.1.0, code 0, so a release is always newer than it.
val releaseCode: Int = providers.gradleProperty("relayarr.code").orNull?.toInt() ?: 0
version = if (releaseCode > 0) "0.1.$releaseCode" else "0.1.0"

// The oldest runtime (the image's LAUNCHER_RUNTIME) this build runs on: raised with the image, when it needs something
// the image has only since (Couchdog's docs/app-updates.md, "A runtime only adds").
val minRuntime = 1

// The oldest Windows runtime (what Setup installs: windows/runtime.txt) this build runs on, its own number, so a change
// to the image never sends Windows installs through Setup, nor the other way round. windows/relayarr-service.xml says
// it, as the LAUNCHER_RUNTIME the service gives the launcher.
val minWindowsRuntime: String = Regex("<env name=\"LAUNCHER_RUNTIME\" value=\"([0-9]+)\"")
    .find(file("windows/relayarr-service.xml").readText())?.groupValues?.get(1)
    ?: error("windows/relayarr-service.xml says no LAUNCHER_RUNTIME")

application {
    mainClass = "relayarr.MainKt"
}

// Built with whatever JDK runs Gradle, for Java 21 and up: the image runs 21, and so can a machine's own Java.
java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        freeCompilerArgs.add("-Xjdk-release=21")
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 21
}

ktor {
    fatJar {
        archiveFileName = "relayarr.jar"
    }
}

dependencies {
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.network.tls.certificates)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.logback.classic)
    implementation(libs.jmdns)
    implementation(libs.flatlaf)
    implementation(libs.jna)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.json.schema.validator)
}

// Its version, where Relayarr reads it at run time (ReleaseCheck.thisVersion).
tasks.processResources {
    inputs.property("version", project.version)
    inputs.property("code", releaseCode)
    filesMatching("relayarr.properties") { expand("version" to project.version, "code" to releaseCode) }
}

// The app bundle the launcher runs (launcher/app-launcher.sh, and Windows' app-launcher.jar): bundle.info and
// relayarr.jar, in build/bundle/ (the image's /app, and Setup's app\) and as build/relayarr-<version>.tar.gz,
// bundle.info first so it's read without unpacking the rest (the file order is by name). The release workflow signs and
// publishes the tar. One bundle for both: each launcher reads the runtime it needs under its own key.
val bundleInfo by tasks.registering {
    val out = layout.buildDirectory.file("bundle-info/bundle.info")
    val info = "name=relayarr\ncode=$releaseCode\nversion=${project.version}\nminRuntime=$minRuntime\nminWindowsRuntime=$minWindowsRuntime\n"
    inputs.property("info", info)
    outputs.file(out)
    doLast { out.get().asFile.writeText(info) }
}

val bundleDir by tasks.registering(Sync::class) {
    into(layout.buildDirectory.dir("bundle"))
    from(bundleInfo)
    from(tasks.named("shadowJar"))
}

tasks.register<Tar>("bundle") {
    archiveFileName = "relayarr-${project.version}.tar.gz"
    destinationDirectory = layout.buildDirectory
    compression = Compression.GZIP
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from(bundleInfo)
    from(tasks.named("shadowJar"))
}

// The launcher Windows' service runs (windows/relayarr-service.xml): Couchdog's, its sources copied unchanged into
// src/launcher (WindowsLauncherTest pins them to the Couchdog commit they're from). Its own small jar, part of what
// Setup installs in Program Files, never of an app bundle, as it's what checks those; only Kotlin's standard library.
val launcher: SourceSet = sourceSets.create("launcher")
dependencies { "launcherImplementation"(kotlin("stdlib")) }
val launcherJar by tasks.registering(Jar::class) {
    archiveFileName = "app-launcher.jar"
    destinationDirectory = layout.buildDirectory.dir("libs")
    manifest { attributes("Main-Class" to "app.couchdog.launcher.MainKt") }
    from(launcher.output)
    // Kotlin's standard library in it, so it runs with java -jar and nothing beside it.
    from(configurations.named(launcher.runtimeClasspathConfigurationName).map { files -> files.map { zipTree(it) } }) {
        exclude("META-INF/versions/**", "META-INF/*.kotlin_module", "META-INF/MANIFEST.MF")
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
sourceSets.named("test") {
    compileClasspath += launcher.output
    runtimeClasspath += launcher.output
}

// Windows' runtime (windows/runtime.txt: its number, its Java and exactly its modules, which Setup's jlink makes): the
// modules Relayarr's jar and the launcher's use (jdeps) must all be in it, and the Java they're built for no newer. A
// Relayarr that needs more fails here, in CI and each release, until the runtime is raised.
tasks.register("checkWindowsRuntime") {
    dependsOn("shadowJar", launcherJar)
    val runtimeFile = layout.projectDirectory.file("windows/runtime.txt")
    val jars = listOf(layout.buildDirectory.file("libs/relayarr.jar"), layout.buildDirectory.file("libs/app-launcher.jar"))
    // The JDK Gradle runs on, as Relayarr is built with it.
    val jdeps = File(System.getProperty("java.home"), if (System.getProperty("os.name").startsWith("Windows")) "bin/jdeps.exe" else "bin/jdeps").path
    inputs.file(runtimeFile)
    val releaseWorkflow = layout.projectDirectory.file(".github/workflows/release.yml")
    doLast {
        // A runtime above 1 sends every Windows install to "run the newest Setup", which only a release that publishes
        // one can answer (#1): until release.yml builds the installer, no Windows runtime is raised.
        check(minWindowsRuntime.toInt() <= 1 || "build-installer.ps1" in releaseWorkflow.asFile.readText()) {
            "windows/relayarr-service.xml raises the Windows runtime to $minWindowsRuntime, but releases publish no Windows " +
                "Setup yet, so Windows installs would be told to run one that doesn't exist: add the release's Windows " +
                "installer job first (https://github.com/relayarr/relayarr/issues/17)"
        }
        val settings = runtimeFile.asFile.readLines().filter { '=' in it && !it.startsWith("#") }
            .associate { it.substringBefore('=') to it.substringAfter('=').trim() }
        val java = settings.getValue("java").toInt()
        val modules = settings.getValue("modules").split(',').toSet()
        check(21 <= java) { "Relayarr is built for Java 21, and Windows runtime ${settings["runtime"]} has Java $java: a new runtime (windows/runtime.txt)" }
        for (jar in jars.map { it.get().asFile }) {
            // As the runtime's Java reads a multi-release jar, as far as this JDK's jdeps can.
            val release = minOf(java, JavaVersion.current().majorVersion.toInt())
            val process = ProcessBuilder(jdeps, "--ignore-missing-deps", "--print-module-deps", "--multi-release", "$release", jar.path)
                .redirectErrorStream(true).start()
            val said = process.inputStream.bufferedReader().readText().trim()
            check(process.waitFor() == 0) { "jdeps failed on ${jar.name}: $said" }
            val missing = said.lines().last().split(',').map { it.trim() }.filter { it.isNotEmpty() && it !in modules }
            check(missing.isEmpty()) { "${jar.name} needs ${missing.joinToString()}, which Windows runtime ${settings["runtime"]} doesn't have: a new runtime (windows/runtime.txt)" }
        }
    }
}
