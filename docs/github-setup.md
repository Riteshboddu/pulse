# Putting Pulse on your GitHub

Recruiters open the repo, read the README, look at the commit history and check that CI is
green. One "initial commit" with 60 files looks generated; a history that grows milestone by
milestone looks like real work, and it is the order to learn it in anyway.

## 1. Create the empty repo

On github.com: **New repository** → name `pulse` (or `pulse-tsdb`) → Public → do NOT add a
README, .gitignore or license (the project has its own) → Create.

## 2. Push milestone by milestone

Unzip the project, then from inside the `pulse` folder:

```bash
git init -b main
git config user.name  "Your Name"
git config user.email "you@example.com"        # the email on your GitHub account

# Week 1: single-node storage engine
git add settings.gradle.kts build.gradle.kts gradle.properties gradlew gradlew.bat gradle .gitignore \
        pulse-core/build.gradle.kts \
        pulse-core/src/main/java/dev/pulse/storage pulse-core/src/test/java/dev/pulse/storage
git commit -m "Storage engine: WAL with group commit, skip-list memtable, SSTables with sparse index and Bloom filters"

# Week 2: compaction and the query language
git add pulse-core/src/main/java/dev/pulse/query pulse-core/src/test/java/dev/pulse/query
git commit -m "Size-tiered compaction and a hand-written query language with aggregates and GROUP BY"

# Week 3: distribution
git add pulse-server Dockerfile Dockerfile.prebuilt .dockerignore docker-compose.yml infra scripts/availability-test.sh scripts/demo-data.sh
git commit -m "3-node cluster: consistent hashing, 2x replication, hinted handoff, scatter-gather queries"

# Week 4: forecasting
git add pulse-core/src/main/java/dev/pulse/forecast pulse-core/src/test/java/dev/pulse/forecast
git commit -m "Distributed forecasting: Holt-Winters fitted by Nelder-Mead on each shard"

# Week 5: benchmarks, RouteForge link, docs, CI
git add .
git commit -m "Benchmarks, crash test, RouteForge demand bridge, docs and CI"

git remote add origin https://github.com/<you>/pulse.git
git push -u origin main
```

Better still: commit each milestone on the day you finish studying and re-typing it.

Notes so each commit builds on its own:
- `settings.gradle.kts` lists all four modules. In the first two commits, trim the
  `include(...)` list to `"pulse-core"` and add the others back when you commit them.
- `QueryExecutor` (week 2) imports the forecast package. In the week-2 commit either include
  `pulse-core/src/main/java/dev/pulse/forecast` too, or commit it with the forecast method
  removed and add it back in week 4. The second is the more honest history.

## 3. Check CI

GitHub → **Actions**: the "CI" workflow runs `./gradlew build` (all tests, including the
3-node cluster test) and short smoke runs of the storage benchmark and the crash test. When it
is green, uncomment the badge line at the top of README.md.

## 4. Polish

- Record a 60-90 second demo: the console at :7001 running a forecast, then
  `docker compose kill pulse-2` while `availability-test.sh` keeps writing. Link it in the README.
- Fill in the Results table with your own measured numbers (docs/measuring.md).
- Run the work as weekly sprints on a GitHub Projects board (one issue per study-guide
  "Do it yourself" task): that is the Agile evidence the plan mentions.
- Pin both repos (RouteForge and Pulse) on your GitHub profile, and link each from the other's README.
