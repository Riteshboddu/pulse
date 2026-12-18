# Results log

Fill this in as you measure. One row per run. Never edit old rows; add new ones.
Raw CSV lines are in `bench/results/` (git-ignored; copy what you keep).

| Date | Metric | Command | Machine / config | Result | Notes (what you changed) |
|---|---|---|---|---|---|
| | Write points/s, 1 node | `bench:writeload --urls :7000` | | | |
| | Write points/s, 3 nodes | `bench:writeload --urls :7001,:7002,:7003` | | | |
| | Query p50 / p99, 7-day aggregate | `bench:queryload` | | | |
| | p50 with vs without index / Bloom | `bench:storage` | | | |
| | Bytes per point after compaction | `bench:storage` | | | |
| | Acked writes lost / crashes | `bench:crash` | | | |
| | Failed writes with a node down; catch-up time | `scripts/availability-test.sh` | | | |
| | Forecast MAE vs naive (synthetic) | `bench:forecast` | | | |
| | Forecast fit time, 1 vs 3 nodes | `scripts/speedup.sh` | | | |
| | AWS cost for the month | Billing console | | | |
