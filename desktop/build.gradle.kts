import java.security.MessageDigest
import java.util.zip.ZipFile

plugins {
    kotlin("jvm")
    application
}

application {
    mainClass = "org.enderlink.desktop.MainKt"
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

group = "org.enderlink"
version = "1.0-SNAPSHOT"

repositories { mavenCentral() }

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":core"))
    implementation(project(":agent"))
    implementation("com.formdev:flatlaf:3.8")
    testImplementation(kotlin("test"))
}

tasks.test { useJUnitPlatform() }

val buildInfoDirectory = layout.buildDirectory.dir("generated/build-info")
val generateBuildInfo = tasks.register("generateBuildInfo") {
    inputs.files(
        rootProject.file("build.gradle.kts"),
        file("build.gradle.kts"),
        fileTree("src/main"),
        project(":core").file("build.gradle.kts"),
        project(":core").fileTree("src/main"),
        project(":agent").file("build.gradle.kts"),
        project(":agent").fileTree("src/main"),
    ).withPropertyName("applicationSources").withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(buildInfoDirectory)
    doLast {
        val digest = MessageDigest.getInstance("SHA-256")
        inputs.files.files.filter { it.isFile }.sortedBy { it.relativeTo(rootDir).invariantSeparatorsPath }.forEach { source ->
            digest.update(source.relativeTo(rootDir).invariantSeparatorsPath.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
            source.inputStream().use { input ->
                val buffer = ByteArray(8192)
                var count = input.read(buffer)
                while (count != -1) {
                    digest.update(buffer, 0, count)
                    count = input.read(buffer)
                }
            }
        }
        val id = digest.digest().joinToString("") { "%02x".format(it) }.take(12)
        val output = buildInfoDirectory.get().file("enderlink-build.properties").asFile
        output.parentFile.mkdirs()
        output.writeText("version=${project.version}\nid=$id\n", Charsets.UTF_8)
    }
}

sourceSets.main { resources.srcDir(buildInfoDirectory) }
tasks.processResources { dependsOn(generateBuildInfo) }


// Native helpers are built separately with Go. Include only distributable files;
// test state, local server keys and enrollment keys never enter the application.
distributions.main {
    contents {
        from(rootProject.file("network-helper/build")) {
            into("network-helper")
            include("windows-amd64/enderlink-network.exe", "windows-amd64/wintun.dll", "windows-amd64/licenses/**",
                "windows-amd64/dependencies.txt", "windows-amd64/SHA256SUMS", "linux-amd64/enderlink-network",
                "linux-amd64/licenses/**", "linux-amd64/dependencies.txt", "linux-amd64/SHA256SUMS")
            // ZIP tasks default to 0644 even when the source binary is executable.
            filesMatching("**/enderlink-network") {
                permissions { unix("rwxr-xr-x") }
            }
        }
    }
}

// Release packaging always rebuilds both helpers before creating the JVM ZIP.
// Ordinary installDist/distZip remain available for local JVM development.
val nativeRoot = rootProject.file("network-helper")
val packageNetworkLinux = tasks.register<Exec>("packageNetworkLinux") {
    workingDir = nativeRoot
    commandLine("go", "run", "./cmd/package", "--target", "linux-amd64")
}
val packageNetworkWindows = tasks.register<Exec>("packageNetworkWindows") {
    workingDir = nativeRoot
    commandLine("go", "run", "./cmd/package", "--target", "windows-amd64")
}
val verifyNetworkPackages = tasks.register("verifyNetworkPackages") {
    dependsOn(packageNetworkLinux, packageNetworkWindows)
    doLast {
        for ((target, binaries) in mapOf(
            "linux-amd64" to listOf("enderlink-network"),
            "windows-amd64" to listOf("enderlink-network.exe", "wintun.dll"),
        )) {
            val directory = nativeRoot.resolve("build/$target")
            require(directory.resolve("dependencies.txt").isFile) { "Missing $target/dependencies.txt" }
            require(directory.resolve("licenses/Go-LICENSE").isFile) { "Missing Go license for $target" }
            if (target == "windows-amd64") {
                require(directory.resolve("licenses/Wintun-LICENSE.txt").isFile) { "Missing Wintun license" }
            }
            val sums = directory.resolve("SHA256SUMS")
            require(sums.isFile) { "Missing $target/SHA256SUMS" }
            val expected = sums.readLines().associate { line ->
                val parts = line.split("  ", limit = 2)
                require(parts.size == 2) { "Invalid $target/SHA256SUMS" }
                parts[1] to parts[0]
            }
            require(expected.keys == binaries.toSet()) { "Incomplete $target/SHA256SUMS" }
            for (binary in binaries) {
                val file = directory.resolve(binary)
                require(file.isFile) { "Missing $target/$binary" }
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val buffer = ByteArray(8192)
                    var count = input.read(buffer)
                    while (count != -1) {
                        digest.update(buffer, 0, count)
                        count = input.read(buffer)
                    }
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                require(actual == expected[binary]) { "SHA-256 mismatch for $target/$binary" }
            }
        }
    }
}

tasks.named("distZip") { mustRunAfter(verifyNetworkPackages) }
tasks.register("releaseDist") {
    dependsOn(verifyNetworkPackages, tasks.named("distZip"))
    doLast {
        val archive = tasks.named<Zip>("distZip").get().archiveFile.get().asFile
        ZipFile(archive).use { zip ->
            val entries = zip.entries().asSequence().toList()
            val names = entries.map { it.name }
            val required = listOf(
                "linux-amd64/enderlink-network", "linux-amd64/dependencies.txt", "linux-amd64/SHA256SUMS",
                "windows-amd64/enderlink-network.exe", "windows-amd64/wintun.dll",
                "windows-amd64/dependencies.txt", "windows-amd64/SHA256SUMS",
            )
            for (path in required) {
                require(names.any { it.endsWith("/network-helper/$path") }) { "Release ZIP lacks $path" }
            }
            for (target in listOf("linux-amd64", "windows-amd64")) {
                require(names.any { it.endsWith("/network-helper/$target/licenses/Go-LICENSE") }) {
                    "Release ZIP lacks Go license for $target"
                }
                if (target == "windows-amd64") {
                    require(names.any { it.endsWith("/network-helper/$target/licenses/Wintun-LICENSE.txt") }) {
                        "Release ZIP lacks Wintun license"
                    }
                }
                val sumsEntry = entries.single { it.name.endsWith("/network-helper/$target/SHA256SUMS") }
                val sums = zip.getInputStream(sumsEntry).bufferedReader().use { it.readLines() }.associate { line ->
                    val parts = line.split("  ", limit = 2)
                    require(parts.size == 2) { "Invalid $target/SHA256SUMS in release ZIP" }
                    parts[1] to parts[0]
                }
                val binaries = if (target == "windows-amd64") setOf("enderlink-network.exe", "wintun.dll")
                    else setOf("enderlink-network")
                require(sums.keys == binaries) { "Incomplete $target/SHA256SUMS in release ZIP" }
                for ((binary, expected) in sums) {
                    val entry = entries.singleOrNull { it.name.endsWith("/network-helper/$target/$binary") }
                        ?: error("Release ZIP lacks $target/$binary")
                    val digest = MessageDigest.getInstance("SHA-256")
                    zip.getInputStream(entry).use { input ->
                        val buffer = ByteArray(8192)
                        var count = input.read(buffer)
                        while (count != -1) {
                            digest.update(buffer, 0, count)
                            count = input.read(buffer)
                        }
                    }
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    require(actual == expected) { "SHA-256 mismatch in release ZIP for $target/$binary" }
                }
            }
            require(names.none { it.contains("/network-helper/") &&
                (it.contains("/state/") || it.contains("/fixtures/") || it.endsWith("enroll.key") ||
                    it.endsWith("config.json") || it.endsWith("privkey.pem"))
            }) { "Release ZIP contains private network state or configuration" }
        }
    }
}
