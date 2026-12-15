plugins {
    kotlin("jvm")
    application
}

application {
    mainClass = "org.enderlink.cli.MainKt"
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

group = "org.enderlink"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

dependencies {
    implementation(project(":core"))
    implementation(project(":agent"))
    implementation("com.googlecode.lanterna:lanterna:3.1.3")
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
    systemProperty("enderlink.agent.classpath", sourceSets.test.get().runtimeClasspath.asPath)
}

tasks.named<JavaExec>("run") {
    standardInput = System.`in`
}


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
