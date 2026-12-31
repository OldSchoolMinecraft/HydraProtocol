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

// Shaded into the jar, and not relocated, as Evolutions Core asks.
val shaded: Configuration by configurations.creating
configurations.compileOnly { extendsFrom(shaded) }
configurations.testImplementation { extendsFrom(shaded) }

dependencies {
    // Evolutions Core 1.1.0, built from retromcorg/Evolutions-Core at 2a87a2e (MIT).
    shaded(files("libs/evolutions-core.jar"))
    // Provided by the server at runtime.
    compileOnly(files("libs/poseidon.jar"))
    // Optional at runtime: the source of each player's oxide permission nodes.
    compileOnly(files("libs/PermissionsEx.jar"))
    // Optional at runtime: the chat filter pet names are put through.
    compileOnly(files("libs/ChatGuard.jar"))

    // PlayerHandler is a Bukkit listener; its tests load it.
    testImplementation(files("libs/poseidon.jar"))
    testImplementation(platform("org.junit:junit-bom:5.10.0"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.jar {
    from(shaded.map { zipTree(it) }) { exclude("META-INF/**") }
    from("libs/evolutions-core.LICENSE") { into("META-INF") }
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
