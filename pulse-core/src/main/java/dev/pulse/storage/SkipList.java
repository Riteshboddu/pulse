package dev.pulse.storage;

import java.util.Comparator;
import java.util.NoSuchElementException;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * A sorted map built as a skip list. This is the in-memory part of the storage engine (the
 * "memtable"), the same structure LevelDB, RocksDB and Redis sorted sets use.
 *
 * <p>Picture several linked lists stacked on top of each other. The bottom list (level 0)
 * holds every entry in sorted order. Each level above holds a random subset of the level
 * below (here each node is promoted with probability 1/4). A search starts at the top, moves
 * right while the next key is smaller, then drops down a level. Like binary search on a
 * linked list:
 *
 * <pre>
 * level 2:  head ---------------------------> 50 ----------------------> null
 * level 1:  head ---------> 20 -------------> 50 -------> 70 ----------> null
 * level 0:  head --> 10 --> 20 --> 30 --> 40 --> 50 --> 60 --> 70 --> 80 -> null
 * </pre>
 *
 * <p>Complexity: get/put/ceiling are O(log n) expected, iteration is O(1) per entry, memory
 * is about n * 1.33 pointers. Why not a balanced tree (TreeMap)? A skip list gives the same
 * bounds with far simpler code (no rotations), and it is the structure lock-free concurrent
 * memtables are built from (Java's ConcurrentSkipListMap). This one is not thread-safe; the
 * engine guards it with a read-write lock.
 */
public final class SkipList<K, V> implements Iterable<Map.Entry<K, V>> {
    private static final int MAX_LEVEL = 16;          // enough for 4^16 ≈ 4 billion entries
    private static final double PROMOTE_P = 0.25;

    private static final class Node<K, V> implements Map.Entry<K, V> {
        final K key;
        V value;
        @SuppressWarnings("unchecked")
        final Node<K, V>[] next;

        @SuppressWarnings("unchecked")
        Node(K key, V value, int levels) {
            this.key = key;
            this.value = value;
            this.next = (Node<K, V>[]) new Node[levels];
        }

        @Override public K getKey() { return key; }
        @Override public V getValue() { return value; }
        @Override public V setValue(V v) { throw new UnsupportedOperationException(); }
    }

    private final Comparator<? super K> cmp;
    private final Node<K, V> head = new Node<>(null, null, MAX_LEVEL);
    private int level = 1;   // number of levels currently in use
    private int size;

    public SkipList(Comparator<? super K> cmp) {
        this.cmp = cmp;
    }

    public int size() {
        return size;
    }

    /** Inserts or replaces. Returns the previous value, or null. */
    public V put(K key, V value) {
        // update[i] = the last node on level i whose key is < key; the new node goes after it.
        @SuppressWarnings("unchecked")
        Node<K, V>[] update = (Node<K, V>[]) new Node[MAX_LEVEL];
        Node<K, V> x = head;
        for (int i = level - 1; i >= 0; i--) {
            while (x.next[i] != null && cmp.compare(x.next[i].key, key) < 0) x = x.next[i];
            update[i] = x;
        }
        Node<K, V> candidate = x.next[0];
        if (candidate != null && cmp.compare(candidate.key, key) == 0) {
            V old = candidate.value;
            candidate.value = value;               // same key: overwrite (newest write wins)
            return old;
        }
        int lvl = randomLevel();
        if (lvl > level) {
            for (int i = level; i < lvl; i++) update[i] = head;
            level = lvl;
        }
        Node<K, V> node = new Node<>(key, value, lvl);
        for (int i = 0; i < lvl; i++) {            // splice into each level, like a linked list insert
            node.next[i] = update[i].next[i];
            update[i].next[i] = node;
        }
        size++;
        return null;
    }

    public V get(K key) {
        Node<K, V> n = ceilingNode(key);
        return n != null && cmp.compare(n.key, key) == 0 ? n.value : null;
    }

    /** Iterates entries with key >= from, in order. */
    public Iterator<Map.Entry<K, V>> iteratorFrom(K from) {
        return new It<>(ceilingNode(from));
    }

    @Override
    public Iterator<Map.Entry<K, V>> iterator() {
        return new It<>(head.next[0]);
    }

    private Node<K, V> ceilingNode(K key) {
        Node<K, V> x = head;
        for (int i = level - 1; i >= 0; i--) {
            while (x.next[i] != null && cmp.compare(x.next[i].key, key) < 0) x = x.next[i];
        }
        return x.next[0];
    }

    /** Coin flips: level 1 always, each extra level with probability 1/4. */
    private static int randomLevel() {
        int lvl = 1;
        ThreadLocalRandom r = ThreadLocalRandom.current();
        while (lvl < MAX_LEVEL && r.nextDouble() < PROMOTE_P) lvl++;
        return lvl;
    }

    private static final class It<K, V> implements Iterator<Map.Entry<K, V>> {
        private Node<K, V> cur;
        It(Node<K, V> start) { this.cur = start; }
        @Override public boolean hasNext() { return cur != null; }
        @Override public Map.Entry<K, V> next() {
            if (cur == null) throw new NoSuchElementException();
            Node<K, V> n = cur;
            cur = cur.next[0];
            return n;
        }
    }
}
