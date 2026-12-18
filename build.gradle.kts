// Settings shared by every module. No Spring Boot here on purpose: Pulse is a database,
// so the interesting code is the code we write ourselves, not framework configuration.
allprojects {
    group = "dev.pulse"
    version = "0.1.0"
    repositories { mavenCentral() }
}

// One place for library versions so every module agrees.
extra["jacksonVersion"] = "2.18.2"
extra["kafkaVersion"] = "3.9.1"

subprojects {
    apply(plugin = "java")

    extensions.configure<JavaPluginExtension> {
        toolchain { languageVersion.set(JavaLanguageVersion.of(21)) }
    }

    dependencies {
        "testImplementation"(platform("org.junit:junit-bom:5.11.4"))
        "testImplementation"("org.junit.jupiter:junit-jupiter")
        "testImplementation"("org.assertj:assertj-core:3.27.3")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<Test> {
        useJUnitPlatform()
        maxHeapSize = "1g"
        testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    }
    tasks.withType<JavaCompile> { options.compilerArgs.addAll(listOf("-parameters", "-Xlint:unchecked")) }
}
