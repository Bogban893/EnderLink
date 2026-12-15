import java.util.Properties

plugins {
    kotlin("jvm")
    application
}

application {
    mainClass = "org.enderlink.agent.MainKt"
}

group = "org.enderlink"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

dependencies {
    implementation(project(":core"))
    implementation("com.google.code.gson:gson:2.13.2")
    testImplementation(kotlin("test"))
    testImplementation(project(":coordinator"))
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}

val networkDefaultsDirectory = layout.buildDirectory.dir("generated/network-defaults")
val generateNetworkDefaults = tasks.register("generateNetworkDefaults") {
    val server = providers.gradleProperty("enderlinkNetworkServer").orElse("")
    val coordinator = providers.gradleProperty("enderlinkCoordinatorServer").orElse("")
    inputs.property("server", server)
    inputs.property("coordinator", coordinator)
    outputs.dir(networkDefaultsDirectory)
    doLast {
        val output = networkDefaultsDirectory.get().file("enderlink-network.properties").asFile
        output.parentFile.mkdirs()
        output.outputStream().use { stream -> Properties().apply {
            setProperty("server", server.get())
            setProperty("coordinator", coordinator.get())
        }.store(stream, "EnderLink network deployment") }
    }
}
sourceSets.main { resources.srcDir(networkDefaultsDirectory) }
tasks.processResources { dependsOn(generateNetworkDefaults) }


// Native helpers are built separately with Go. Include only distributable files;
// test state, local server keys and enrollment keys never enter the application.
distributions.main {
    contents {
        from(rootProject.file("network-helper/build")) {
            into("network-helper")
            include("windows-amd64/enderlink-network.exe", "windows-amd64/wintun.dll", "windows-amd64/licenses/**",
                "windows-amd64/dependencies.txt", "windows-amd64/SHA256SUMS", "linux-amd64/enderlink-network",
                "linux-amd64/licenses/**", "linux-amd64/dependencies.txt", "linux-amd64/SHA256SUMS")
        }
    }
}
