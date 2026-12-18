# Decision log

One line per decision: what, why, and what we gave up. These are interview answers.
Add your own as you change things.

| # | Decision | Why | Trade-off / alternative |
|---|---|---|---|
| 1 | Plain Java 21, no Spring | It is a database: the interesting code should be ours, and every class should be explainable | Hand-written HTTP routing, config and metrics (small, but more code) |
| 2 | LSM tree (WAL + memtable + SSTables) instead of a B-tree | Time series are write-heavy and append-mostly; LSM turns writes into sequential appends | Reads may touch several files (mitigated by Bloom filters, sparse index, compaction); background I/O |
| 3 | Skip list for the memtable | O(log n) like a balanced tree, much simpler code, and the basis of lock-free memtables | Not thread-safe as written; guarded by a read-write lock |
| 4 | WAL record per batch with length + CRC32C | Detects torn writes and corruption on replay; one record per batch keeps overhead low | A torn batch is dropped whole, which is correct because it was never acknowledged |
| 5 | Group commit for fsync | fsync costs the same for 1 or 100 records; sharing it multiplies throughput under concurrency | A lone writer still pays a full fsync per batch |
| 6 | `PULSE_FSYNC=none` option | Shows the cost of durability in the benchmark | Unsafe on power loss; never the default |
| 7 | Sparse index (one entry per 1024-point block) | Fits in memory for any file size; a range query reads only overlapping blocks | Must read a whole block to find a point inside it |
| 8 | Bloom filter per SSTable over series keys | Skips files without the series at zero I/O; ~10 bits per key for 1% false positives | No help when every file has every series (live ingest); the benchmark shows exactly when it helps |
| 9 | Delta-of-delta timestamps + XOR values, byte-aligned | Most of Gorilla's compression with simple code | Bit-level Gorilla packs tighter; measure before optimizing |
| 10 | Size-tiered compaction of adjacent files | Simple, low write amplification, keeps "newest wins" correct | Temporary 2x disk during a big merge; time-window compaction would suit retention better |
| 11 | MANIFEST rewritten atomically (temp + fsync + rename) | One source of truth for live files; crash at any point is safe | Rewrites the whole (tiny) file each time |
| 12 | Coarse read-write lock; readers hold it for the scan | Easy to reason about; deletes after compaction cannot hit a reader | Long scans delay the table swap; production engines use ref-counted versions |
| 13 | Shard by series name, not by time | A series query never spans nodes; aggregates need no merging | One very hot series is limited to 2 nodes |
| 14 | HTTP + text line protocol between nodes | Zero dependencies, debuggable with curl | Slower than gRPC/binary; first thing to change if the profiler says so |
| 15 | Consistent hashing with 64 virtual nodes | Adding a node moves ~1/N of series; load spreads evenly; a dead node's load spreads over all survivors | Ring must be identical on every node (static config here) |
| 16 | Replication factor 2, ack after both replicas | The plan's requirement; survives any single node loss | Write latency = the slower replica; 2x storage |
| 17 | Sloppy quorum + hinted handoff (Dynamo) | Writes stay available with a node down and still get 2 durable copies | Hints are not queryable; hint holder dying for good loses the catch-up (needs anti-entropy) |
| 18 | Leaderless: every node coordinates | No leader election, no single point of failure, simpler than Raft | No linearizability under concurrent overwrites of the same key |
| 19 | Heartbeat failure detector, 1 s interval, 2 misses | Simple and fast enough for 3 nodes | Each node has its own view; gossip would be needed at larger scale |
| 20 | Read mode `all`: both replicas answer, more complete answer wins | Covers the window where a returned node has not replayed hints yet | 2x read work; `PULSE_READ_MODE=one` halves it |
| 21 | Virtual threads for HTTP handling and fan-out | Blocking code reads top to bottom; fan-out cannot exhaust a pool and deadlock two nodes | Needs Java 21; avoid `synchronized` around blocking calls (we use ReentrantLock) |
| 22 | Holt-Winters additive | Captures level, trend and a seasonal cycle; cheap; interpretable parameters | Can't model two seasons at once (daily and weekly): pick SEASON per use |
| 23 | Fit by Nelder-Mead on sigmoid-transformed parameters, 4 restarts | Derivative-free, robust in 3 dimensions; transform removes the (0,1) bounds | Local minima possible (restarts reduce it); slower than an analytic gradient |
| 24 | Seasonal naive as the baseline | The honest bar for seasonal data; often hard to beat | None: report it even when Holt-Winters loses |
| 25 | Forecast work split by series across nodes | Each fit only needs its own series, which is local: no data moves | Uneven series counts per node bound the speedup |
| 26 | Bridge writes 1 point per order with a deterministic timestamp | At-least-once Kafka + idempotent upsert = no double counting | Two orders in the same zone, second and 1-in-1000 offset collide (rare) |
| 27 | Synthetic backfill only behind `BACKFILL_DAYS` with loud logs | RouteForge's simulator has no daily pattern; a demo needs one | Must never be quoted as real accuracy |
| 28 | Free-plan AWS: 3 x t3.micro or one instance with Compose | Real multi-host numbers at no cost | 1 GB RAM per node; build jars locally (Dockerfile.prebuilt) |
