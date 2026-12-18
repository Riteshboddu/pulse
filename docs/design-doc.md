# Pulse design doc

Status: v1, built. Author: Ritesh. Reviewers: you, in the interview.

## 1. Problem

RouteForge knows how many orders arrived in each city zone, but only after they arrive.
Drivers could be positioned before a lunch or dinner rush if we could answer two questions
quickly: "how many orders did each zone get per 15 minutes over the last week?" and "how many
will it get in the next two hours?" That needs a store built for time series, and a forecast
that runs close to the data.

Pulse is that store: a small distributed time-series database with forecasting built into
its query language.

## 2. Requirements

Functional
- Write points `(series, field, timestamp, value)`; same key twice = overwrite (idempotent).
- Query a time range of one series or a glob (`zone_*`): raw points, aggregates
  (count/sum/avg/min/max/first/last/stddev/percentiles), downsampled with `GROUP BY interval`.
- `FORECAST`: fit a seasonal model on each series' history and predict the next N steps.
- List series (`SHOW SERIES`).

Non-functional
- **Durability**: an acknowledged write survives a process crash (and, with fsync, a power
  loss) on either of its two replicas. Goal: 0 acknowledged writes lost.
- **Availability**: with 1 of 3 nodes down, writes still get 2 copies and reads are complete.
- **Write-heavy**: tens of thousands of points per second per node on a laptop.
- **Read latency**: a 7-day hourly aggregate of one series in milliseconds.
- **Cost**: runs on one laptop or 3 small EC2 instances; no paid services.
- **Explainable**: every core data structure hand-written, each file readable in one sitting.

Out of scope (v1): deletes and retention, authentication, multi-field tags/indexes, schema,
strong consistency across replicas under concurrent overwrites, rebalancing data when nodes
join, cross-datacenter replication.

## 3. API

| Endpoint | Body | Answer |
|---|---|---|
| `POST /write` | line protocol: `series field=value[,f2=v2] [ts_ms]` per line | 204 stored with 2 copies · 400 bad input · 503 not enough live nodes (retry is safe) |
| `GET /query?q=` / `POST /query` | query text | JSON: `series[]` with `rows: [[t, v]]`, `nodes` (who did what), `took_ms`, `errors` |
| `GET /cluster` | | ring, membership as this node sees it, pending hints, storage stats |
| `GET /metrics` | | Prometheus text |
| `POST /internal/write[?hint_for=n]` | line protocol | node-to-node replication or a hint |
| `POST /internal/query` | `{query, now, series[]}` | the node's share of a scatter-gather query |
| `GET /internal/series?pattern=` | | the node's local keys |

Why HTTP + text instead of gRPC: zero dependencies and curl-debuggable. The write benchmark
shows whether parsing text matters; it is the first thing to swap if it does (decision 14).

## 4. Data model and on-disk format

Key = `series|field`, sorted by (key, timestamp). Sharding is by **series**, so all fields of
a series are on the same nodes and a per-series query never needs two nodes.

Per node, `data/<node>/storage/`:

```
MANIFEST              live SSTables, newest first, + next sequence number (rewritten atomically)
wal-00000042.log      active write-ahead log segment
sst-00000037.sst      immutable sorted files
```

WAL record: `[len][crc32c][varint count, (key, ts, value)*]`, one per write batch.

SSTable:
```
[block][crc] ... [sparse index: key, minTs, maxTs, offset, length, count per block]
[Bloom filter over keys] [footer: offsets, point count, magic]
```
Block = up to 1024 points of one key, timestamps delta-of-delta varint encoded, values XOR'd
with the previous value (Gorilla-style, byte-aligned). The storage benchmark reports the
resulting bytes per point.

## 5. Write path (one node)

1. Encode the batch (outside any lock).
2. Take the engine's write lock; append the record to the WAL (no fsync yet); insert into
   the skip-list memtable; if the memtable is over 8 MB, freeze it and start a new WAL
   segment. Release the lock.
3. `fsync` the WAL up to our record's position. If another writer's fsync already covered it,
   return at once (**group commit**).
4. Acknowledge.

Background thread: flush the oldest frozen memtable to an SSTable (temp file → fsync →
rename), publish it in the MANIFEST, then delete its WAL segment. Then ask the compaction
policy whether a run of similar-sized adjacent files should be merged.

Backpressure: if 2 frozen memtables are waiting, writers block until a flush finishes.

## 6. Read path (one node)

Hold the read lock; collect matching points from the memtable, frozen memtables and every
SSTable (newest first). For each SSTable: Bloom filter (skip if "no"), binary search the
sparse index for the first block with `maxTs >= from`, read blocks until `minTs >= to`. Merge
the sources with "newest wins" on equal timestamps. Then aggregate in one pass over the
sorted points.

## 7. Distribution

- **Placement**: consistent-hash ring, 64 virtual nodes per node, FNV-1a + mix. A series'
  preference list is the distinct nodes met walking clockwise; the first 2 are its replicas.
- **Writes**: the coordinator (any node) sends each replica its points in parallel, one
  request per node. A replica that is down or fails gets its points sent to the next node in
  the preference list as a durable **hint**. Ack only when every series has 2 copies on 2
  distinct nodes. Otherwise 503, and the client retries (writes are idempotent).
- **Hinted handoff**: hints are WAL files per target. A timer (and the "peer is back"
  event) renames the live hint file, replays it in chunks of 5,000 points, then deletes it.
- **Failure detection**: each node pings every peer each second; 2 misses (or one failed real
  request) = DOWN; one success = UP. Each node has its own view; no consensus.
- **Reads**: glob → ask live nodes for matching keys → plan one request per node →
  parallel requests on virtual threads → merge. In read mode `all`, both replicas answer and
  the one that scanned more points wins (after an outage the stale replica has fewer); a node
  that fails mid-query is retried on the other replica.
- **Forecasts**: one replica per series, chosen by hash to spread work; each node fits its
  series on a thread pool; the coordinator merges per-series forecasts and sums them into a
  cluster-wide total (point forecasts of an additive model add up).

Consistency: W = 2 (with sloppy quorum), R = 1 or 2, N = 2. Without failures R + W > N, so a
read sees every acknowledged write. During and right after a failure, reads still see every
write (the surviving replica has all of them), but a replica that just came back may be
missing hinted data until replay finishes; read mode `all` covers that window by preferring
the more complete answer.

## 8. Forecasting

Holt-Winters additive (level, trend, seasonality). Parameters α, β, γ ∈ (0, 1) minimize the
sum of squared one-step-ahead errors over the training window: a nonlinear least-squares
problem, solved with a hand-written Nelder-Mead simplex on sigmoid-transformed variables,
restarted from 4 starting points. History is first regularized to one value per STEP (empty
buckets = 0 for counts). Baseline: seasonal naive ("same hour last week"); both are scored by
the same rolling-origin backtest (`bench:forecast`).

## 9. Failure modes

| Failure | What happens | Tested by |
|---|---|---|
| Process killed mid-write | Unacknowledged batch may be lost (client got no 204); WAL replay restores every acknowledged one; torn tail detected by length/CRC and ignored | `bench:crash` (100 kill -9), `WriteAheadLogTest` |
| Killed during flush/compaction | Temp file or unpublished SSTable deleted at startup; MANIFEST still lists the old files; WAL still present | `StorageEngineTest.ignoresUnpublishedFilesLeftByACrash`, crash test with 1 MB memtables |
| Disk corruption in a block | CRC mismatch → read fails loudly instead of returning wrong data | `SSTableReader.readBlock` |
| One node down | Writes: hints on the third node; reads: the other replica; forecasts: the other replica | `ClusterIntegrationTest`, `scripts/availability-test.sh` |
| Two nodes down | Writes 503 (cannot make 2 copies); reads of series with a live replica still work | `ClusterIntegrationTest.rejectsWritesWhenTwoOfThreeNodesAreDown` |
| Node holding hints dies for good | Those hinted writes exist only on the other replica; the returned node stays behind | Known gap: needs anti-entropy (Merkle trees), section 11 |
| Hint replay of an old value after a newer overwrite | Last arrival wins, so the old value could reappear | Known gap: needs per-write versions (Cassandra cell timestamps) |
| Bridge crash between Pulse write and Kafka commit | Events re-read; deterministic keys make the re-write a no-op | `OrderPointsTest` |

## 10. Capacity (back of the envelope)

RouteForge: ~50 zones × 1 point per order. Even 100 orders/s city-wide is 8.6 M points/day,
about 30 MB/day at ~3.5 bytes/point (×2 replicas). A year fits on one small disk. The
bottleneck is not storage but query fan-out and fitting: 50 zones × a few ms per fit is
trivial; 100,000 series (e.g. per-store, per-SKU demand) is where spreading fits over nodes pays.

## 11. Scaling it further

- **More nodes**: the ring moves only ~1/N of series when a node joins; needs a streaming
  rebalance (send the moved ranges, then switch ownership) which v1 does not implement.
- **Anti-entropy**: per-series Merkle trees compared between replicas in the background.
- **Hot series**: one huge series lives on 2 nodes; shard by (series, time bucket) instead.
- **Retention**: drop whole SSTables whose maxTs is older than the retention (cheap with
  time-window compaction).
- **Faster ingest**: binary protocol, per-node batching on the coordinator, more WAL segments.
- **Consensus**: Raft per shard for linearizable writes, if the use case ever needs it.
