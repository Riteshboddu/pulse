# Study guide: own every line before the interview

Amazon interviewers spend 15+ minutes on a resume project and push until you say "I don't
know". Work through Pulse milestone by milestone (one per week, matching the plan). For each:
read the files in the order listed, run the tests, then close the files and **re-type the
core logic from memory**. The tests tell you when you have it right. Then answer the
questions out loud without notes.

> Rule of thumb: if you can't whiteboard it, delete it from the resume or learn it.

---

## Milestone 1: single-node storage engine (week 1)

**Read, in order**
1. `storage/Point.java`, `SeriesKey.java`, `VarInts.java`
2. `SkipList.java` → `SkipListTest`
3. `MemTable.java`
4. `WriteAheadLog.java` → `WriteAheadLogTest`
5. `BlockCodec.java` → `BlockCodecTest`, `BloomFilter.java` → `BloomFilterTest`
6. `SSTableWriter.java` → `SSTableReader.java`
7. `Manifest.java`, `StorageEngine.java` (write path and `recover()` first) → `StorageEngineTest`

**Concepts**: LSM tree vs B-tree, write amplification, sequential vs random I/O, fsync and the
page cache, torn writes, checksums, group commit, skip list levels and expected cost, varints
and zigzag, delta-of-delta, XOR float compression, Bloom filter maths, sparse vs dense index,
atomic rename, crash consistency.

**Do it yourself**: re-type `SkipList.put` and `WriteAheadLog.replay`. Then add a `delete` as a
tombstone value (a special marker that shadows older values and is dropped by compaction).

**Questions**
- Walk me through a write from the HTTP request to the disk. When exactly is it acknowledged?
  _After the WAL record is appended and fsynced (group commit). The memtable insert happened under the lock before the fsync._
- The process dies right after the fsync but before the HTTP reply. Is that a lost write? _No: it is stored but unacknowledged; the client retries and the upsert makes the retry harmless._
- What is a torn write and how do you detect it? _A record cut short by a crash; the length runs past the end of file or the CRC fails; replay stops there._
- Why a skip list and not a HashMap? _We need sorted order for range scans and for writing sorted files._ Not a TreeMap? _Same complexity; simpler code; the basis of lock-free memtables._
- Expected height and cost of a skip list with p = 1/4? _log4(n) levels; O(log n) search; ~1.33 pointers per node._
- How many hash functions and bits for 1% false positives? _~9.6 bits per key, k = 7._ Can a Bloom filter return a false negative? _Never._
- Why is the index "sparse"? What does a lookup cost? _One entry per 1024-point block; binary search O(log B), then read only overlapping blocks._
- How does group commit increase throughput? _One fsync covers every record appended before it; writers waiting behind it return immediately._
- What happens if we crash halfway through writing an SSTable? _Only a .tmp exists; it is deleted at startup; the WAL still has the data._

## Milestone 2: compaction and queries (week 2)

**Read**: `MergeIterator.java`, `CompactionPolicy.java`, `SizeTieredCompaction.java`, the
background half of `StorageEngine` (`flushOldestFrozen`, `compactOnce`, `mergeTables`), then
`query/Lexer.java`, `Parser.java`, `Query.java`, `Aggregation.java`, `QueryExecutor.java`,
`ParserTest`, `QueryExecutorTest`. Run `./gradlew :bench:storage`.

**Concepts**: k-way merge with a heap, "newest wins" shadowing, size-tiered vs leveled vs
time-window compaction, read/write/space amplification; lexing vs parsing, grammars, LL(1),
recursive descent, ASTs, sealed interfaces; bucketed aggregation, nearest-rank percentiles.

**Do it yourself**: add `FILL(previous)` to GROUP BY so empty buckets appear. Then implement
time-window compaction as a second `CompactionPolicy` and compare it in the benchmark.

**Questions**
- Complexity of merging F files with N points total? _O(N log F) time, O(F) memory._
- Why must compaction merge *adjacent* files only? _The merged file takes the place of its inputs in the age order; skipping a newer file would let an old value shadow a newer overwrite._
- Your benchmark: why does the Bloom filter barely help after live ingest, but help after a backfill? _Live ingest puts every series in every file, so "might contain" is always yes._
- Why does a compacted file answer the query with fewer block reads? _Each block holds 1024 points of one series instead of small per-flush slices._
- Draw the parse tree of `SELECT p99(lat) FROM api WHERE time > now() - 1h GROUP BY 5m`.
- How would you add `OR` to WHERE? _A new grammar level (or-expr := and-expr {OR and-expr}); time ranges become a union of intervals._

## Milestone 3: make it distributed (week 3)

**Read**: `cluster/HashRing.java` (+ `ringMovesFewSeriesWhenANodeIsAdded`), `Membership.java`,
`PeerClient.java`, `HintStore.java`, `Coordinator.java` (write, then scatter), `LocalNode.java`,
`HttpApi.java`, `PulseNode.java`, `ClusterIntegrationTest`. Run `./scripts/availability-test.sh`.

**Concepts**: consistent hashing and virtual nodes, replication factor, quorums (N, W, R),
sloppy quorum and hinted handoff (Dynamo), failure detectors and why "dead" vs "slow" is
undecidable, scatter-gather, timeouts, idempotency, virtual threads, CAP and PACELC.

**Do it yourself**: add a `PULSE_WRITE_ACKS=1` mode that acknowledges after the first replica
and replicates the second in the background. Measure latency and explain the new failure mode.

**Questions**
- Why consistent hashing instead of `hash % 3`? _Adding a node moves ~1/4 of series instead of ~3/4._ Why virtual nodes? _Even load, and a dead node's load spreads over all survivors._
- Kill pulse-3. What exactly happens to the next write for a series stored on pulse-3 and pulse-1? _pulse-1 gets it directly; pulse-2 gets it as a hint for pulse-3 and fsyncs it; the client gets 204 with 2 copies._
- pulse-3 comes back. How does it catch up? How long did it take in your test? _Hints replay in 5,000-point chunks; quote the script's number._
- Is Pulse CP or AP? _AP for writes (sloppy quorum keeps accepting); reads stay complete with one node down. No linearizability._
- Two clients overwrite the same point at the same time through different coordinators. What do the replicas end up with? _Possibly different values: no ordering across coordinators. Fix: per-write versions or a leader per shard._
- What if the node holding hints also dies forever? _Those writes exist on one replica only until an anti-entropy repair; we have not built Merkle-tree repair._
- Why can a request fan-out deadlock with a fixed thread pool? _Node A's threads all wait on B, whose threads all wait on A._ How do virtual threads avoid it? _No pool to exhaust._
- Why does throughput look higher while a node is down in the availability test? _Hints are WAL appends only (no memtable/compaction), so the substitute does less work; the cost is paid at replay, where you can see the latency spike._

## Milestone 4: forecasting (week 4)

**Read**: `forecast/NelderMead.java` (+ Rosenbrock test), `HoltWinters.java`, `SeasonalNaive.java`,
`Accuracy.java`, `QueryExecutor.forecast` and `regularize`, `Coordinator.forecast`,
`bench/ForecastBench.java`, `FitSpeedup.java`. Run `./gradlew :bench:forecast` and `./scripts/speedup.sh`.

**Concepts**: exponential smoothing as a first-order IIR low-pass filter, level/trend/season
decomposition, one-step-ahead errors, least squares, convex vs non-convex, derivative-free
optimization, simplex moves, change of variables for bounds, local minima and restarts,
backtesting (rolling origin), MAE/RMSE/MAPE and the zero problem, data parallelism, Amdahl's law.

**Do it yourself**: implement the gradient of SSE with respect to α by finite differences and
use gradient descent instead of Nelder-Mead. Compare fit quality and time. Then add a damped trend.

**Questions**
- Write the three Holt-Winters update equations. What does α near 1 mean? _Level follows the latest value; little smoothing._
- Why is fitting nonlinear? _The parameters multiply each other through the recursion, so SSE is a high-degree polynomial in them._
- Why Nelder-Mead? Its weakness? _No derivatives needed, good in 3-D; it can stall at local minima, hence 4 restarts._
- How do you keep α in (0, 1) with an unconstrained optimizer? _Optimize u with α = sigmoid(u)._
- Your model vs same-hour-last-week: by how much, on what data? _Quote `bench:forecast`, and say "synthetic"._
- Why does fitting distribute so well? _Each series' fit needs only that series, which is local to its node: embarrassingly parallel, no data movement._
- Why wasn't the 3-node speedup 3x on your laptop? _The 3 containers share the same cores; per-node series counts are uneven; the coordinator's fan-out and merge are serial (Amdahl)._

## Milestone 5: AWS, load tests and the RouteForge link (week 5)

**Read**: `routeforge-bridge/.../OrderPoints.java`, `DemandBridge.java`, `SyntheticHistory.java`,
`docker-compose*.yml`, `Dockerfile`, `docs/aws-deploy.md`, `docs/measuring.md`.

**Questions**
- How does the bridge avoid double counting when Kafka redelivers? _Commit offsets after writing; the point key is derived from the order, so a re-write is an upsert of the same value._
- Why is the forecast topic keyed by zone? _Per-zone ordering, and a consumer per zone set._
- What did you measure that surprised you, and what did you change because of it?
- How would this change for 1 million series across 50 cities? _More nodes (ring rebalance), shard hot series by time, retention by dropping old files, a binary protocol, gossip membership, anti-entropy._
- What would you do differently if you started over? _Have a real answer: e.g. time-window compaction from day one, or Raft per shard if overwrites mattered._

---

## The 2-minute project pitch (practise until it is natural)

"Pulse is a distributed time-series database I wrote from scratch in Java. Each node is an
LSM tree: a write-ahead log with group commit, a skip-list memtable, and immutable sorted
files with a sparse index, Bloom filters and Gorilla-style compression, merged by background
compaction. Three nodes share data with consistent hashing and keep two copies of every
write; when a node dies, the others accept its writes as hints and replay them when it comes
back. I measured zero lost acknowledged writes across [X] kill -9 crashes. The query language
can also forecast: each node fits Holt-Winters models for its own series by minimizing squared
error with a Nelder-Mead optimizer I wrote, which beat a same-hour-last-week baseline by [X]%
on synthetic demand. RouteForge feeds its zone order counts into it and gets demand forecasts back."
