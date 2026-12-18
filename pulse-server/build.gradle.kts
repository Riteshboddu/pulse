// A Pulse node: HTTP API + cluster logic around pulse-core.
// The HTTP server is the JDK's built-in com.sun.net.httpserver, and peers talk to each
// other with java.net.http.HttpClient, so the only library is Jackson for JSON.
plugins { application }

dependencies {
    implementation(project(":pulse-core"))
    implementation("com.fasterxml.jackson.core:jackson-databind:${rootProject.extra["jacksonVersion"]}")
}

application { mainClass.set("dev.pulse.server.PulseNode") }

// A single runnable jar with dependencies inside (used by the Dockerfile and the crash test).
tasks.register<Jar>("fatJar") {
    archiveFileName.set("pulse-node.jar")
    manifest { attributes["Main-Class"] = "dev.pulse.server.PulseNode" }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)
    from({ configurations.runtimeClasspath.get().filter { it.name.endsWith(".jar") }.map { zipTree(it) } })
}

dependencies {
    testImplementation("com.fasterxml.jackson.core:jackson-databind:${rootProject.extra["jacksonVersion"]}")
}
