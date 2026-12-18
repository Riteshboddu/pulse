package dev.pulse.storage;

import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;

/**
 * K-way merge of sorted iterators into one sorted iterator, with duplicates removed.
 *
 * <p>Classic algorithm: put the head of each input in a min-heap; repeatedly pop the
 * smallest, output it, and push the next element from the same input. With k inputs and n
 * total entries this is O(n log k) time and O(k) memory, so compaction can merge files far
 * larger than RAM.
 *
 * <p>Inputs are given newest first. When two inputs hold the same (key, timestamp), the
 * newest input wins and the older copies are dropped. That is how an overwrite in a newer
 * file "shadows" the old value.
 */
public final class MergeIterator implements Iterator<Entry> {

    private record Head(Entry entry, int rank, Iterator<Entry> source) {}

    private static final Comparator<Head> ORDER = Comparator
            .comparing((Head h) -> h.entry().key())
            .thenComparingLong(h -> h.entry().timestamp())
            .thenComparingInt(Head::rank);           // lower rank = newer source, comes out first

    private final PriorityQueue<Head> heap = new PriorityQueue<>(ORDER);
    private Entry next;

    /** @param newestFirst sorted inputs, index 0 is the most recent data */
    public MergeIterator(List<Iterator<Entry>> newestFirst) {
        for (int i = 0; i < newestFirst.size(); i++) {
            Iterator<Entry> it = newestFirst.get(i);
            if (it.hasNext()) heap.add(new Head(it.next(), i, it));
        }
        advance();
    }

    private void advance() {
        next = null;
        if (heap.isEmpty()) return;
        Head top = pop();
        next = top.entry();
        // Drop older copies of the same (key, timestamp).
        while (!heap.isEmpty()
                && heap.peek().entry().timestamp() == next.timestamp()
                && heap.peek().entry().key().equals(next.key())) {
            pop();
        }
    }

    private Head pop() {
        Head h = heap.poll();
        if (h.source().hasNext()) heap.add(new Head(h.source().next(), h.rank(), h.source()));
        return h;
    }

    @Override public boolean hasNext() { return next != null; }

    @Override public Entry next() {
        if (next == null) throw new NoSuchElementException();
        Entry e = next;
        advance();
        return e;
    }
}
