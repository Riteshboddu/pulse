// Reproducible benchmarks. Every resume number should come from one of these runs.
//   ./gradlew :bench:storage      in-process: write rate, bytes/point, query latency with/without index and Bloom filters
//   ./gradlew :bench:forecast     Holt-Winters vs seasonal-naive accuracy on seeded synthetic demand
//   ./gradlew :bench:crash        kill -9 a real node process N times, count lost acknowledged writes
//   ./gradlew :bench:writeload    HTTP write load against a running cluster (with --verify)
//   ./gradlew :bench:queryload    HTTP query latency against a running cluster
//   ./gradlew :bench:fitspeedup   distributed forecast fit time against a running cluster
// Options pass through: ./gradlew :bench:storage -Pargs="--series 50 --days 7"
plugins { java }

dependencies {
    implementation(project(":pulse-core"))
    implementation("com.fasterxml.jackson.core:jackson-databind:${rootProject.extra["jacksonVersion"]}")
}

fun registerBench(name: String, main: String, desc: String) = tasks.register<JavaExec>(name) {
    group = "benchmark"
    description = desc
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set(main)
    workingDir = rootProject.projectDir
    args = (project.findProperty("args") as String?)?.split(" ")?.filter { it.isNotBlank() } ?: emptyList()
    jvmArgs("-Xmx2g")
}

registerBench("storage", "dev.pulse.bench.StorageBench", "Storage engine: write rate, bytes per point, query latency")
registerBench("forecast", "dev.pulse.bench.ForecastBench", "Forecast accuracy: Holt-Winters vs seasonal naive")
registerBench("writeload", "dev.pulse.bench.WriteLoad", "HTTP write throughput against a running cluster")
registerBench("queryload", "dev.pulse.bench.QueryLoad", "HTTP query latency against a running cluster")
registerBench("fitspeedup", "dev.pulse.bench.FitSpeedup", "Distributed forecast fit time against a running cluster")
registerBench("crash", "dev.pulse.bench.CrashTest", "Durability: kill -9 a node repeatedly and check acknowledged writes").configure {
    dependsOn(":pulse-server:fatJar")
    systemProperty("pulse.jar", project(":pulse-server").layout.buildDirectory.file("libs/pulse-node.jar").get().asFile.absolutePath)
}
