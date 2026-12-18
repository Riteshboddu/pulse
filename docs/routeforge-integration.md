# RouteForge + Pulse: zone demand forecasting

```
RouteForge order-service ──orders.created──► pulse-bridge ──POST /write──► Pulse (3 nodes)
                                                 │  every 60 s:
                                                 │  FORECAST sum(orders) FROM zone_* NEXT 2h STEP 15m SEASON 1d TRAINING 7d
                         ◄──demand.forecast──────┘  and GET :7100/forecast
```

- Each `OrderCreated` event becomes one point `zone_<geohash5> orders=1 <ts>`. The timestamp
  is the order's creation second plus a millisecond offset derived from its order id, so a
  redelivered event lands on the same key (no double counting) and distinct orders rarely
  collide. See `OrderPoints`.
- Offsets are committed only after Pulse acknowledged the write (with 2 copies).
- Forecasts are published per zone to the Kafka topic `demand.forecast` (key = zone, JSON with
  15-minute predicted order counts, clamped at 0) and served at `GET :7100/forecast`.

## Run it

```bash
# 1. RouteForge (in the routeforge folder): infrastructure and services
docker compose up -d --build
# 2. Pulse + bridge (in the pulse folder). Joins RouteForge's "routeforge_default" network.
docker compose -f docker-compose.yml -f docker-compose.routeforge.yml up -d --build
# 3. Orders (in the routeforge folder)
./gradlew :simulator:run --args="--drivers 20 --orders-per-min 60"
# 4. Watch
curl -s localhost:7100/forecast | head -40
docker compose logs -f pulse-bridge
# In the Pulse console (http://localhost:7001):
#   SELECT sum(orders) FROM zone_* WHERE time > now() - 1h GROUP BY 5m
```

## About the demo history

RouteForge's simulator generates orders at a constant rate and has only been running for a
few minutes, so there is no daily pattern to learn. The compose overlay sets
`BACKFILL_DAYS=14`: the first time the bridge sees a zone, it writes 14 days of **synthetic**
order history with a lunch and dinner peak (and logs a WARNING for each zone). That makes the
demo forecast meaningful. Set `BACKFILL_DAYS=0` once you have real history, and never quote
accuracy measured on backfilled zones.

## The next step (a good week-6 task)

Use the forecast inside RouteForge: a small consumer in dispatch-service reads
`demand.forecast` and, every few minutes, moves idle drivers toward the zones with the highest
predicted demand for the next 30 minutes. Measure the effect with the simulator: average
pickup distance and on-time rate with and without repositioning. That turns the forecast into
a customer-facing result, which is the strongest way to close the story.
