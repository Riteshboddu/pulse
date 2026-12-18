# Pulse

**A distributed time-series database with built-in forecasting, written from scratch in Java.**
Pulse stores metrics such as "orders per zone per minute", answers range and aggregate
queries in a small query language, and can forecast a series with a seasonal model fitted on
the node that holds it. It is sharded across 3 nodes with 2 copies of every write, keeps
working when a node dies, and plugs into [RouteForge](https://github.com/<you>/routeforge) to
forecast delivery demand per city zone.

Java 21 · no framework · storage engine, query parser and optimizer written by hand · Docker · GitHub Actions

<!-- After pushing to GitHub, add the CI badge:
![CI](https://github.com/<you>/pulse/actions/workflows/ci.yml/badge.svg) -->

```sql
SELECT sum(orders) FROM zone_* WHERE time > now() - 7d GROUP BY 1h
FORECAST sum(orders) FROM zone_tdr1q NEXT 6h STEP 1h SEASON 1d TRAINING 28d
```

## Architecture

```mermaid
flowchart LR
    C[Client / RouteForge bridge] -- POST /write, /query --> N1
    subgraph Cluster [3 nodes, any node coordinates]
      N1[pulse-1<br/>coordinator + storage]
      N2[pulse-2<br/>coordinator + storage]
      N3[pulse-3<br/>coordinator + storage]
    end
    N1 -- replica write / hint --> N2
    N1 -- replica write / hint --> N3
    N1 -- scatter: query piece --> N2
    N1 -- scatter: query piece --> N3
```

Inside each node:

```mermaid
flowchart TB
    W[write] --> WAL[(write-ahead log<br/>group commit fsync)]
    WAL --> MT[memtable<br/>skip list]
    MT -- full --> FL[flush]
    FL --> SST[(SSTables<br/>delta + XOR compressed blocks<br/>sparse index · Bloom filter)]
    SST -- similar sizes --> CP[size-tiered compaction<br/>k-way merge]
    CP --> SST
    Q[query] --> P[hand-written parser] --> EX[executor<br/>aggregates · GROUP BY · FORECAST]
    EX --> MT
    EX --> SST
    EX --> HW[Holt-Winters<br/>fitted by Nelder-Mead]
```

- **Write**: the coordinator hashes the series name onto a consistent-hash ring, sends the
  points to the 2 replicas in parallel, and answers 204 only after both have them in an
  fsynced write-ahead log. If a replica is down, the third node keeps a durable *hint* for
  it and replays it when the node returns (hinted handoff, from Amazon's Dynamo paper).
- **Read**: for `zone_*` the coordinator asks each live node which series it has, sends each
  node one request for its share ("scatter"), and merges the answers ("gather").
- **Forecast**: each node fits a Holt-Winters model for its own series, in parallel on all
  its cores; the coordinator merges per-series forecasts and their total.

| Module | What it is |
|---|---|
| `pulse-core` | Storage engine, query language, forecasting. Zero dependencies. |
| `pulse-server` | HTTP API (JDK HttpServer on virtual threads), hash ring, failure detector, replication, hinted handoff, scatter-gather |
| `bench` | Benchmarks and the crash test. Every number in the results table comes from here |
| `routeforge-bridge` | Kafka `orders.created` → Pulse; Pulse forecasts → Kafka `demand.forecast` |

## Quick start

You need Docker and Java 21.

```bash
docker compose up -d --build        # 3 nodes on :7001 :7002 :7003 (first build takes a few minutes)
./scripts/demo-data.sh              # 14 days of synthetic hourly orders for 12 zones
```

Open **http://localhost:7001** for the query console (any node works). Then:

```bash
curl -X POST localhost:7001/write --data-binary $'zone_tdr1q orders=3 1765980000000\nzone_tdr1w orders=5'
curl -G localhost:7002/query --data-urlencode "q=SELECT sum(orders) FROM zone_* WHERE time > now() - 1d GROUP BY 6h"
curl localhost:7001/cluster          # ring, membership, pending hints, storage stats
docker compose kill pulse-2          # writes and reads keep working; restart it and watch the hints drain
```

Run the tests: `./gradlew build` (32 tests, including a 3-node cluster test that kills a node and checks the hints replay).

With RouteForge: see [docs/routeforge-integration.md](docs/routeforge-integration.md).

## Query language

```
SELECT [fn(]field[)] FROM series_or_glob [WHERE time <op> <time> [AND ...]] [GROUP BY <duration>] [LIMIT n]
FORECAST [fn(]field[)] FROM series_or_glob NEXT <duration> [STEP d] [SEASON d] [TRAINING d] [MODEL holt_winters|naive] [AS OF <time>]
SHOW SERIES [FROM glob]
```

- functions: `count sum avg min max first last stddev p50 p90 p95 p99 percentile(field, 99.9)`
- times: `now() - 7d`, epoch milliseconds, `'2026-12-01'`, `'2026-12-01T10:00:00Z'`
- durations: `ms s m h d w`
- write format (line protocol): `series field=value[,field2=value] [timestamp_ms]`

FORECAST defaults: `STEP 1h SEASON 1d TRAINING 28d MODEL holt_winters`, aggregate `avg` (use
`sum` for counts). Empty buckets count as 0 for `sum`/`count` and carry the last value for
gauges. Holt-Winters needs at least 2 seasons of history.

## Cost of every operation

n = points in the memtable, F = SSTable files, B = blocks per file (≈ points / 1024),
k = points returned, S = series, V = virtual nodes on the ring, m = season length,
L = training length in steps.

| Operation | Time | Disk I/O | Where |
|---|---|---|---|
| Write a batch of b points | O(b log n) memtable inserts | 1 sequential WAL append; 1 fsync shared by all concurrent writers (group commit) | `StorageEngine.writeEntries` |
| Flush memtable | O(n) (already sorted) | 1 sequential file write + fsync + rename | `SSTableWriter.write` |
| Compaction of F' files, N points | O(N log F') k-way merge | read N, write ≤ N sequentially | `MergeIterator`, `SizeTieredCompaction` |
| Range scan of one series | O(log n + F·(k_hash + log B) + k) | only the blocks overlapping the range; files whose Bloom filter says "no" are skipped with no I/O | `StorageEngine.scan`, `SSTableReader.scan` |
| Same scan without the sparse index | O(F·B) | every block of every file | `--no-index` in the benchmark |
| GROUP BY aggregate | O(k) single pass (percentiles O(k log k)) | as the scan | `QueryExecutor.select` |
| Parse a query | O(tokens), LL(1) | none | `Lexer`, `Parser` |
| Find a series' replicas | O(log V) | none | `HashRing.preferenceList` |
| Fit Holt-Winters | O(restarts × iterations × L) ≈ 4 × 300 × L | the training range scan | `HoltWinters.fit`, `NelderMead` |
| Distributed FORECAST of S series | O(S·fit / (nodes × cores)) wall time | each node scans only its own series | `Coordinator.scatter` |
| Recovery after a crash | O(WAL size) replay | read WAL segments once, write 1 SSTable | `StorageEngine.recover` |

## Results

Every number must come from a script in this repo, run on a machine you name. See
[docs/measuring.md](docs/measuring.md) for each command and [docs/results.md](docs/results.md)
to log runs.

| Metric | How it is measured | Result |
|---|---|---|
| Write throughput, 1 node and 3 nodes | `./gradlew :bench:writeload` against `:7000` and `:7001-7003` | _run it_ |
| Query p50 / p99, 7-day range aggregate | `./gradlew :bench:queryload` | _run it_ |
| Same query with and without sparse index / Bloom filters | `./gradlew :bench:storage` | _run it_ |
| Bytes per point after compaction | `./gradlew :bench:storage` | _run it_ |
| Acknowledged writes lost across 100 kill -9 crashes | `./gradlew :bench:crash` | _run it_ |
| Failed writes and catch-up time while a node is killed | `./scripts/availability-test.sh` | _run it_ |
| Forecast error vs seasonal-naive baseline | `./gradlew :bench:forecast` (synthetic data) | _run it_ |
| Forecast fit time, 1 node vs 3 nodes | `./scripts/speedup.sh` | _run it_ |

## Documentation

- [Design doc](docs/design-doc.md): requirements, data model, storage format, replication, failure handling, scaling
- [Decision log](docs/decision-log.md): every major choice, why, and what it costs
- [Study guide](docs/study-guide.md): read the code in this order, re-type it, then practise these interview questions
- [Measuring](docs/measuring.md): how to produce every number honestly
- [RouteForge integration](docs/routeforge-integration.md)
- [AWS deployment](docs/aws-deploy.md): 3 small instances on the free plan, billing alarm first
- [Pushing to GitHub](docs/github-setup.md): one commit per milestone

## Project layout

```
pulse-core/src/main/java/dev/pulse/
  storage/    Point, SkipList, MemTable, WriteAheadLog, BlockCodec, BloomFilter,
              SSTableWriter, SSTableReader, MergeIterator, SizeTieredCompaction, Manifest, StorageEngine
  query/      Lexer, Parser, Query (AST), Aggregation, QueryExecutor
  forecast/   NelderMead, HoltWinters, SeasonalNaive, Accuracy
pulse-server/src/main/java/dev/pulse/server/
  cluster/    HashRing, Membership, PeerClient, HintStore
  Coordinator, LocalNode, HttpApi, LineProtocol, Metrics, PulseNode;  resources/static/index.html (console)
bench/        StorageBench, ForecastBench, CrashTest, WriteLoad, QueryLoad, FitSpeedup
routeforge-bridge/   DemandBridge, OrderPoints, SyntheticHistory (demo only)
scripts/      demo-data.sh, availability-test.sh, speedup.sh
```
