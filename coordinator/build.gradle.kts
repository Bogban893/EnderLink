plugins {
    kotlin("jvm")
    application
}

application {
    mainClass = "org.enderlink.coordinator.MainKt"
}

group = "org.enderlink"
version = "1.0-SNAPSHOT"

repositories { mavenCentral() }

dependencies {
    implementation(project(":core"))
    implementation("com.google.code.gson:gson:2.13.2")
    testImplementation(kotlin("test"))
}

kotlin { jvmToolchain(21) }
tasks.test { useJUnitPlatform() }
