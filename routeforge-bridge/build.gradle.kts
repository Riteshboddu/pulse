// Connects the two projects: reads RouteForge's orders.created events from Kafka, stores
// per-zone order counts in Pulse, and publishes Pulse's demand forecasts back to Kafka.
plugins { application }

dependencies {
    implementation("org.apache.kafka:kafka-clients:${rootProject.extra["kafkaVersion"]}")
    implementation("com.fasterxml.jackson.core:jackson-databind:${rootProject.extra["jacksonVersion"]}")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.16")
}

application { mainClass.set("dev.pulse.bridge.DemandBridge") }

tasks.register<Jar>("fatJar") {
    archiveFileName.set("pulse-bridge.jar")
    manifest { attributes["Main-Class"] = "dev.pulse.bridge.DemandBridge" }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)
    from({ configurations.runtimeClasspath.get().filter { it.name.endsWith(".jar") }.map { zipTree(it) } })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
}
