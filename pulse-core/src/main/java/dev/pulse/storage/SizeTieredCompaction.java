package dev.pulse.storage;

import java.util.ArrayList;
import java.util.List;

/**
 * Size-tiered compaction (the Cassandra default): group files of similar size into "tiers"
 * and merge a tier once it holds {@code minThreshold} files.
 *
 * <p>Why it works: every flush creates a small file. Four small files merge into one medium
 * file, four medium into one large, and so on. Each point is rewritten about log4(total/flush)
 * times (the "write amplification"), and a query touches at most a few files per tier
 * ("read amplification"). Merging everything every time would keep reads cheap but rewrite
 * the whole database on every flush.
 *
 * <p>Trade-off: size-tiered needs up to 2x disk space temporarily during a big merge. Leveled
 * compaction bounds space and read cost better but writes more. For append-mostly time
 * series, size-tiered is a reasonable, simple default.
 */
public final class SizeTieredCompaction implements CompactionPolicy {
    private final int minThreshold;
    private final int maxThreshold;

    public SizeTieredCompaction(int minThreshold, int maxThreshold) {
        this.minThreshold = minThreshold;
        this.maxThreshold = maxThreshold;
    }

    /**
     * @param tables newest first. Only ADJACENT tables (in age order) are merged together, so the
     *               merged file can take their place in the age order and "newest wins" still holds
     *               for overwritten points. Flushes produce similar-sized files back to back, so in
     *               practice the small new files are always adjacent.
     */
    @Override
    public List<SSTableReader> pick(List<SSTableReader> tables) {
        List<List<SSTableReader>> runs = new ArrayList<>();
        List<SSTableReader> current = new ArrayList<>();
        double avg = 0;
        for (SSTableReader t : tables) {
            if (current.isEmpty() || (t.fileBytes() <= avg * 2 && t.fileBytes() >= avg / 2)) {
                current.add(t);
                avg = current.stream().mapToLong(SSTableReader::fileBytes).average().orElse(0);
            } else {
                runs.add(current);
                current = new ArrayList<>(List.of(t));
                avg = t.fileBytes();
            }
        }
        if (!current.isEmpty()) runs.add(current);
        // Prefer the run with the smallest files: cheapest merge, and it removes the most files per byte written.
        List<SSTableReader> best = List.of();
        double bestAvg = Double.MAX_VALUE;
        for (List<SSTableReader> run : runs) {
            if (run.size() < minThreshold) continue;
            double a = run.stream().mapToLong(SSTableReader::fileBytes).average().orElse(0);
            if (a < bestAvg) {
                bestAvg = a;
                best = run.subList(0, Math.min(run.size(), maxThreshold));
            }
        }
        return best;
    }
}
