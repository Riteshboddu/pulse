package dev.pulse.server;

import dev.pulse.query.ForecastResult;
import dev.pulse.query.Query;
import dev.pulse.query.QueryExecutor;
import dev.pulse.query.SeriesResult;
import dev.pulse.server.cluster.HintStore;
import dev.pulse.storage.Entry;
import dev.pulse.storage.StorageEngine;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Everything this node does with its OWN data: apply replicated writes, keep hints for other
 * nodes, and run query pieces on the series it was asked about. Forecast fits run on a pool of
 * {@code forecastThreads} threads, so one node also uses all its cores.
 */
public final class LocalNode implements AutoCloseable {
    private final StorageEngine engine;
    private final QueryExecutor executor;
    private final HintStore hints;
    private final ExecutorService fitPool;

    public LocalNode(StorageEngine engine, HintStore hints, int forecastThreads) {
        this.engine = engine;
        this.executor = new QueryExecutor(engine);
        this.hints = hints;
        this.fitPool = Executors.newFixedThreadPool(forecastThreads, r -> {
            Thread t = new Thread(r, "pulse-forecast");
            t.setDaemon(true);
            return t;
        });
    }

    /** {@code hintFor} null: store in our engine. Otherwise: keep as a hint for that node. */
    public void applyWrite(List<Entry> entries, String hintFor) throws IOException {
        if (hintFor == null) engine.writeEntries(entries);
        else hints.store(hintFor, entries);
    }

    public List<String> keysMatching(String pattern) {
        return executor.matchingKeys(pattern);
    }

    public List<SeriesResult> select(Query.Select q, List<String> series) throws IOException {
        List<SeriesResult> out = new ArrayList<>(series.size());
        for (String s : series) out.add(executor.select(q, s));
        return out;
    }

    public List<ForecastResult> forecast(Query.Forecast q, List<String> series) throws IOException {
        List<Future<ForecastResult>> futures = new ArrayList<>();
        for (String s : series) futures.add(fitPool.submit(() -> executor.forecast(q, s)));
        List<ForecastResult> out = new ArrayList<>(series.size());
        for (Future<ForecastResult> f : futures) {
            try {
                out.add(f.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            } catch (ExecutionException e) {
                throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
            }
        }
        return out;
    }

    public StorageEngine engine() { return engine; }
    public HintStore hints() { return hints; }

    @Override
    public void close() throws IOException {
        fitPool.shutdownNow();
        hints.close();
        engine.close();
    }
}
