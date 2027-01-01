import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.URI
import java.security.MessageDigest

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
// the image has only since (relaunch's README, "The runtime number": a runtime only adds).
val minRuntime = 1

// The oldest Windows runtime (what Setup installs: windows/runtime.txt) this build runs on, its own number, so a change
// to the image never sends Windows installs through Setup, nor the other way round. windows/relayarr-service.xml says
// it, as the LAUNCHER_RUNTIME the service gives the launcher.
val minWindowsRuntime: String = Regex("<env name=\"LAUNCHER_RUNTIME\" value=\"([0-9]+)\"")
    .find(file("windows/relayarr-service.xml").readText())?.groupValues?.get(1)
    ?: error("windows/relayarr-service.xml says no LAUNCHER_RUNTIME")

// The oldest Mac runtime (what mac/install.sh puts there: mac/runtime.txt) this build runs on, a number of its own too.
// The launch agent (mac/io.github.relayarr.relayarr.plist) says it.
val minMacRuntime: String = Regex("<key>LAUNCHER_RUNTIME</key>\\s*<string>([0-9]+)</string>")
    .find(file("mac/io.github.relayarr.relayarr.plist").readText())?.groupValues?.get(1)
    ?: error("mac/io.github.relayarr.relayarr.plist says no LAUNCHER_RUNTIME")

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
    implementation(libs.ktor.server.websockets)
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

// The app bundle the launcher runs (relaunch: launcher/relaunch.sh, and relaunch.jar on Windows and a Mac): bundle.info and
// relayarr.jar, in build/bundle/ (the image's /app, Setup's app\ and a Mac package's app/) and as build/relayarr-<version>.tar.gz,
// bundle.info first so it's read without unpacking the rest (the file order is by name). The release workflow signs and
// publishes the tar. One bundle for all: each launcher reads the runtime it needs under its own key.
val bundleInfo by tasks.registering {
    val out = layout.buildDirectory.file("bundle-info/bundle.info")
    val info = "name=relayarr\ncode=$releaseCode\nversion=${project.version}\nminRuntime=$minRuntime\nminWindowsRuntime=$minWindowsRuntime\nminMacRuntime=$minMacRuntime\n"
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

// The launcher Windows' service (windows/relayarr-service.xml) and a Mac's launch agent run: relaunch's jar (https://github.com/couchdog-tv/relaunch),
// the release launcher/relaunch.sh says on its second line, downloaded from that release and checked against its
// SHA256SUMS, committed as launcher/relaunch.SHA256SUMS (WindowsLauncherTest checks both files are that release's). Part
// of what Setup installs in Program Files, never of an app bundle, as it's what checks those.
val relaunchJar by tasks.registering {
    val sums = layout.projectDirectory.file("launcher/relaunch.SHA256SUMS")
    val script = layout.projectDirectory.file("launcher/relaunch.sh")
    val out = layout.buildDirectory.file("relaunch/relaunch.jar")
    inputs.files(sums, script)
    outputs.file(out)
    doLast {
        val release = Regex("^# relaunch ([0-9.]+) ").find(script.asFile.readLines()[1])?.groupValues?.get(1)
            ?: error("launcher/relaunch.sh's second line says no relaunch release")
        val sum = sums.asFile.readLines().firstNotNullOfOrNull { Regex("""^([0-9a-f]{64})  relaunch\.jar$""").find(it)?.groupValues?.get(1) }
            ?: error("launcher/relaunch.SHA256SUMS has no relaunch.jar")
        val url = "https://github.com/couchdog-tv/relaunch/releases/download/v$release/relaunch.jar"
        // A download that stalls fails the build rather than hanging it.
        val connection = URI(url).toURL().openConnection().apply { connectTimeout = 30_000; readTimeout = 60_000 }
        val bytes = connection.getInputStream().use { it.readBytes() }
        val got = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        check(got == sum) { "$url's sha256 is $got, not $sum as launcher/relaunch.SHA256SUMS says" }
        val file = out.get().asFile
        file.parentFile.mkdirs()
        file.writeBytes(bytes)
    }
}

// Windows' runtime (windows/runtime.txt: its number, its Java and exactly its modules, which Setup's jlink makes): the
// modules Relayarr's jar and the launcher's use (jdeps) must all be in it, and the Java they're built for no newer. A
// Relayarr that needs more fails here, in CI and each release, until the runtime is raised.
// WindowsLauncherTest calls relaunch.jar's own expand and readEnvFile, loaded from the jar on a class loader of its own.
tasks.test {
    dependsOn(relaunchJar)
    systemProperty("relaunch.jar", layout.buildDirectory.file("relaunch/relaunch.jar").get().asFile.path)
    // What relayarr.properties says (processResources), for ReleaseCheck's test of reading it.
    systemProperty("relayarr.version", project.version.toString())
    systemProperty("relayarr.code", releaseCode.toString())
}

// Relayarr's protocol over sources kept in memory, for the protocol's conformance kit (src/test/kotlin/relayarr/KitTarget.kt):
// `./gradlew kitTarget --args=8789`, then the kit with the code it prints. CI runs the kit against it (test.yml).
tasks.register<JavaExec>("kitTarget") {
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "relayarr.KitTarget"
}

// Windows' and a Mac's, each with its own runtime.txt.
for ((system, folder) in listOf("Windows" to "windows", "Mac" to "mac")) tasks.register("check${system}Runtime") {
    dependsOn("shadowJar", relaunchJar)
    val runtimeFile = layout.projectDirectory.file("$folder/runtime.txt")
    val jars = listOf(layout.buildDirectory.file("libs/relayarr.jar"), layout.buildDirectory.file("relaunch/relaunch.jar"))
    // The JDK Gradle runs on, as Relayarr is built with it.
    val jdeps = File(System.getProperty("java.home"), if (System.getProperty("os.name").startsWith("Windows")) "bin/jdeps.exe" else "bin/jdeps").path
    inputs.file(runtimeFile)
    doLast {
        val settings = runtimeFile.asFile.readLines().filter { '=' in it && !it.startsWith("#") }
            .associate { it.substringBefore('=') to it.substringAfter('=').trim() }
        val java = settings.getValue("java").toInt()
        val modules = settings.getValue("modules").split(',').toSet()
        check(21 <= java) { "Relayarr is built for Java 21, and $system runtime ${settings["runtime"]} has Java $java: a new runtime ($folder/runtime.txt)" }
        for (jar in jars.map { it.get().asFile }) {
            // As the runtime's Java reads a multi-release jar, as far as this JDK's jdeps can.
            val release = minOf(java, JavaVersion.current().majorVersion.toInt())
            val process = ProcessBuilder(jdeps, "--ignore-missing-deps", "--print-module-deps", "--multi-release", "$release", jar.path)
                .redirectErrorStream(true).start()
            val said = process.inputStream.bufferedReader().readText().trim()
            check(process.waitFor() == 0) { "jdeps failed on ${jar.name}: $said" }
            val missing = said.lines().last().split(',').map { it.trim() }.filter { it.isNotEmpty() && it !in modules }
            check(missing.isEmpty()) { "${jar.name} needs ${missing.joinToString()}, which $system runtime ${settings["runtime"]} doesn't have: a new runtime ($folder/runtime.txt)" }
        }
    }
}
