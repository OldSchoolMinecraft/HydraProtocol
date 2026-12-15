plugins {
    id("java")
}

repositories {
    mavenCentral()
}

java {
    // Poseidon servers run on Java 8.
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(8))
    }
}

dependencies {
    // Provided by the server at runtime.
    compileOnly(files("libs/poseidon.jar"))
    // Optional at runtime: the source of each player's oxide permission nodes.
    compileOnly(files("libs/PermissionsEx.jar"))
    // Optional at runtime: the chat filter pet names are put through.
    compileOnly(files("libs/ChatGuard.jar"))
    // Substituted by the included TCPModem build (settings.gradle.kts) and bundled into the jar.
    implementation("org.example:TCPModem:1.0-SNAPSHOT")

    // PlayerHandler is a Bukkit listener; its tests load it.
    testImplementation(files("libs/poseidon.jar"))
    testImplementation(platform("org.junit:junit-bom:5.10.0"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

// A plugin jar has to carry its libraries: unpack TCPModem into it.
tasks.jar {
    dependsOn(configurations.runtimeClasspath)
    from({ configurations.runtimeClasspath.get().filter { it.name.endsWith(".jar") }.map { zipTree(it) } })
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
