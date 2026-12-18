# Measuring: where every number comes from

Never write a number on the resume that you did not produce with one of these commands.
Every benchmark appends a CSV line (date, host, cores, settings, result) to `bench/results/`.
Copy the ones you quote into [results.md](results.md) with the machine and what you changed.

Start the cluster first for the HTTP benchmarks: `docker compose up -d --build`.

## 1. Write throughput: 1 node vs 3 nodes

```bash
docker compose --profile solo up -d pulse-solo
./gradlew :bench:writeload -Pargs="--urls http://localhost:7000 --seconds 60"
./gradlew :bench:writeload -Pargs="--urls http://localhost:7001,http://localhost:7002,http://localhost:7003 --seconds 60"
./gradlew :bench:writeload -Pargs="... --threads 16 --batch 1000"      # find the plateau
```
Quote: acknowledged points/s, p99 latency, threads, batch size, fsync mode, CPU cap
(`PULSE_CPUS`), machine. Remember the 3-node cluster stores every point **twice**, so on one
laptop it does 2x the disk work of the solo node with the same cores. On a laptop, 3 nodes can
be slower than 1; on 3 EC2 instances they should not be. Explain whichever you see.

In-process engine only (no HTTP, no replication), to see the cost of fsync:
`./gradlew :bench:storage` → the two `WRITE fsync=...` lines.

## 2. Query latency, and what the index and Bloom filters buy

```bash
./gradlew :bench:queryload -Pargs="--url http://localhost:7001 --load true"    # first run loads 7 days x 100 series
./gradlew :bench:queryload -Pargs="--url http://localhost:7001 --queries 2000 --concurrency 8"
./gradlew :bench:storage                                                       # index / Bloom on vs off, 3 file layouts
```
`queryload` is end to end (HTTP, coordinator, replica, JSON). `storage` isolates the engine and
prints p50/p99 and blocks read per query for each layout and configuration. Both run with a
warm OS page cache: say "in-memory working set" when quoting.

## 3. Storage efficiency

`./gradlew :bench:storage` prints bytes per point after flush and after full compaction, for
count-like values. Add `-Pargs="--values gauge"` for noisy float values (expect more bytes).

## 4. Durability

```bash
./gradlew :bench:crash                                    # 100 kill -9 crashes, ~4 minutes
./gradlew :bench:crash -Pargs="--iterations 300 --max-ms 1000"
```
Prints acknowledged points, lost points (goal 0), restarts that hit a torn WAL tail, and
startup time. Limit: SIGKILL does not drop the OS page cache. To test power loss you would need
a VM you can hard-reset (or dm-flakey on Linux); say so if asked.

## 5. Availability and catch-up

```bash
./scripts/availability-test.sh pulse-2 60
```
Kills a node a third of the way into a write load, restarts it a third later, then verifies
every acknowledged point. Quote: failed requests while the node was down, lost points, the
throughput/latency dip in the timeline, and "caught up N ms after restart".

## 6. Forecast accuracy

```bash
./gradlew :bench:forecast
./gradlew :bench:forecast -Pargs="--seed 2"      # repeat with other seeds; report the range, not the best
./gradlew :bench:forecast -Pargs="--noise 3"     # noisier demand
```
Synthetic data with daily and weekly patterns; rolling-origin backtest; MAE/RMSE/MAPE for
Holt-Winters (daily and weekly season) and both naive baselines. Quote it as "on synthetic
demand". For a real-data claim, backtest on RouteForge history once you have weeks of it.

## 7. Distributed forecast speedup

```bash
./scripts/speedup.sh                 # 1000 series, same CPU cap per node, 1 node vs 3 nodes
SERIES=3000 PULSE_CPUS=1 ./scripts/speedup.sh
```
On one machine the 3 nodes share its cores: with 4 cores and PULSE_CPUS=2 the ideal is 2x,
not 3x. On AWS run one node per instance (aws-deploy.md) for the honest 3-node number.

## 8. Cost

Billing alarm first (aws-deploy.md). Quote the actual bill from the Billing console.
