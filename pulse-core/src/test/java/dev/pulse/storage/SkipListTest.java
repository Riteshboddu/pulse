package dev.pulse.storage;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

class SkipListTest {

    @Test
    void behavesLikeTreeMapUnderRandomOperations() {
        SkipList<Integer, Integer> skip = new SkipList<>(Comparator.naturalOrder());
        TreeMap<Integer, Integer> tree = new TreeMap<>();
        Random r = new Random(42);
        for (int i = 0; i < 20_000; i++) {
            int k = r.nextInt(5_000), v = r.nextInt();
            assertThat(skip.put(k, v)).isEqualTo(tree.put(k, v));
        }
        assertThat(skip.size()).isEqualTo(tree.size());
        List<Integer> keys = new ArrayList<>();
        for (Map.Entry<Integer, Integer> e : skip) keys.add(e.getKey());
        assertThat(keys).containsExactlyElementsOf(tree.keySet());
        for (int i = 0; i < 1_000; i++) {
            int k = r.nextInt(6_000);
            assertThat(skip.get(k)).isEqualTo(tree.get(k));
            Iterator<Map.Entry<Integer, Integer>> it = skip.iteratorFrom(k);
            Integer ceiling = tree.ceilingKey(k);
            if (ceiling == null) assertThat(it.hasNext()).isFalse();
            else assertThat(it.next().getKey()).isEqualTo(ceiling);
        }
    }
}
