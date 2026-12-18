#!/usr/bin/env bash
# Loads 14 days of SYNTHETIC hourly order counts for 12 zones, so the console has something
# to show without RouteForge. Then try, at http://localhost:7001:
#   SELECT sum(orders) FROM zone_* WHERE time > now() - 2d GROUP BY 1h
#   FORECAST sum(orders) FROM zone_* NEXT 12h STEP 1h SEASON 1d TRAINING 14d
set -euo pipefail
URL=${1:-http://localhost:7001}
NOW_H=$(( $(date +%s) / 3600 ))
awk -v now_h="$NOW_H" 'BEGIN {
  srand(7);
  split("tdr1q tdr1w tdr1y tdr1z tdr34 tdr35 tdr36 tdr37 tdr3h tdr3j tdr3k tdr3m", zones, " ");
  for (z = 1; z <= 12; z++) {
    base = 2 + z % 5;
    for (h = now_h - 14 * 24; h < now_h; h++) {
      hod = h % 24; dow = int(h / 24) % 7;
      peak = 2.5 * exp(-((hod - 13) ^ 2) / 4.5) + 3.5 * exp(-((hod - 20) ^ 2) / 4.5);
      mean = base * (0.3 + peak) * (dow == 2 || dow == 3 ? 1.3 : 1.0);   # Sat/Sun (1970-01-01 was a Thursday)
      n = int(mean + sqrt(mean) * (rand() + rand() + rand() - 1.5) * 1.4 + 0.5); if (n < 0) n = 0;
      printf "zone_%s orders=%d %d\n", zones[z], n, h * 3600000;
    }
  }
}' > /tmp/pulse-demo.lp
curl -sf -X POST --data-binary @/tmp/pulse-demo.lp "$URL/write" && echo "loaded $(wc -l < /tmp/pulse-demo.lp) points into $URL"
