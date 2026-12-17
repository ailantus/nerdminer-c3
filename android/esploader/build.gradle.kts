plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjvm-default=all")
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    testImplementation("com.fazecast:jSerialComm:2.11.0")
}

tasks.register<JavaExec>("flashDevice") {
    group = "verification"
    description = "USB seri port üzerinden ESP32-C3'e firmware yükler (donanım gerekir)."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("FlashDeviceKt")
    args = listOf(
        project.findProperty("port")?.toString() ?: "/dev/ttyACM0",
        project.findProperty("bin")?.toString() ?: "firmware.bin",
    )
}
