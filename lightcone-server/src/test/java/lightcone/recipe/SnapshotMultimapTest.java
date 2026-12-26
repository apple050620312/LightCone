package lightcone.recipe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.LinkedHashMultimap;
import com.google.common.collect.SetMultimap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class SnapshotMultimapTest {

    @Test
    void 隨機操作的結果與順序和LinkedHashMultimap相同() {
        for (int seed = 0; seed < 200; ++seed) {
            final Random random = new Random(seed);
            final SetMultimap<Integer, String> expected = LinkedHashMultimap.create();
            for (int i = 0; i < 20; ++i) {
                expected.put(random.nextInt(4), "值" + random.nextInt(30));
            }
            final SetMultimap<Integer, String> actual = new SnapshotMultimap<>(expected);
            for (int step = 0; step < 300; ++step) {
                final int key = random.nextInt(4);
                final String value = "值" + random.nextInt(30);
                final List<String> some = List.of(value, "值" + random.nextInt(30), "值" + random.nextInt(30));
                switch (random.nextInt(18)) {
                    case 0, 1, 2 -> assertEquals(expected.put(key, value), actual.put(key, value));
                    case 3 -> assertEquals(expected.get(key).add(value), actual.get(key).add(value));
                    case 4, 5 -> assertEquals(expected.get(key).remove(value), actual.get(key).remove(value));
                    case 6 -> assertEquals(expected.remove(key, value), actual.remove(key, value));
                    case 7 -> {
                        if (random.nextInt(10) == 0) {
                            expected.get(key).clear();
                            actual.get(key).clear();
                        }
                    }
                    case 8 -> assertEquals(expected.values().removeIf(value::equals), actual.values().removeIf(value::equals));
                    case 9 -> assertEquals(expected.get(key).addAll(some), actual.get(key).addAll(some));
                    case 10 -> assertEquals(expected.get(key).retainAll(some) , actual.get(key).retainAll(some));
                    case 11 -> assertEquals(expected.get(key).removeAll(some), actual.get(key).removeAll(some));
                    case 12 -> assertEquals(expected.get(key).removeIf(value::equals), actual.get(key).removeIf(value::equals));
                    case 13 -> assertEquals(expected.entries().removeIf(entry -> entry.getValue().equals(value)), actual.entries().removeIf(entry -> entry.getValue().equals(value)));
                    case 14 -> assertEquals(expected.entries().remove(Map.entry(key, value)), actual.entries().remove(Map.entry(key, value)));
                    case 15 -> assertEquals(new ArrayList<>(expected.replaceValues(key, some)), new ArrayList<>(actual.replaceValues(key, some)));
                    case 16 -> {
                        if (random.nextInt(10) == 0) {
                            assertEquals(new ArrayList<>(expected.removeAll(key)), new ArrayList<>(actual.removeAll(key)));
                        }
                    }
                    default -> assertEquals(expected.containsEntry(key, value), actual.containsEntry(key, value));
                }
                assertEquals(expected.size(), actual.size());
                assertEquals(new ArrayList<>(expected.get(key)), new ArrayList<>(actual.get(key)));
                assertEquals(expected.get(key).stream().toList(), actual.get(key).stream().toList());
                assertEquals(expected.entries().contains(Map.entry(key, value)), actual.entries().contains(Map.entry(key, value)));
                assertEquals(new ArrayList<>(expected.entries()), new ArrayList<>(actual.entries()));
                assertEquals(expected.entries().stream().toList(), actual.entries().stream().toList());
            }
            assertEquals(expected, actual);
            assertEquals(actual, expected);
            // 外掛會複製一份，改好再換上去
            assertEquals(new ArrayList<>(LinkedHashMultimap.create(expected).entries()), new ArrayList<>(LinkedHashMultimap.create(actual).entries()));
            actual.clear();
            assertTrue(actual.isEmpty() && actual.entries().isEmpty() && !actual.entries().iterator().hasNext());
        }
    }

    @Test
    void 走訪時可以移除() {
        final SnapshotMultimap<String, Integer> map = new SnapshotMultimap<>(LinkedHashMultimap.create());
        for (int i = 0; i < 6; ++i) {
            map.put(i % 2 == 0 ? "偶" : "奇", i);
        }
        assertThrows(IllegalStateException.class, () -> map.entries().iterator().remove());
        final List<Integer> seen = new ArrayList<>();
        for (final Iterator<Map.Entry<String, Integer>> each = map.entries().iterator(); each.hasNext(); ) {
            final Map.Entry<String, Integer> entry = each.next();
            seen.add(entry.getValue());
            if (entry.getValue() < 4) {
                each.remove();
            }
        }
        assertEquals(List.of(0, 1, 2, 3, 4, 5), seen);
        assertEquals(List.of(Map.entry("偶", 4), Map.entry("奇", 5)), new ArrayList<>(map.entries()));
        for (final Iterator<Integer> each = map.get("奇").iterator(); each.hasNext(); ) {
            each.next();
            each.remove();
        }
        assertFalse(map.containsKey("奇"));
        assertEquals(1, map.size());
    }

    @Test
    void 走訪途中這一種全部移除又加入時看到開始那一刻的內容() {
        final SnapshotMultimap<String, Integer> map = new SnapshotMultimap<>(LinkedHashMultimap.create());
        map.putAll("一", List.of(1, 2, 3));
        final Iterator<Integer> each = map.get("一").iterator();
        assertEquals(1, each.next());
        map.removeAll("一");
        map.put("一", 9);
        assertEquals(2, each.next());
        assertEquals(3, each.next());
        assertFalse(each.hasNext());
        assertEquals(List.of(9), new ArrayList<>(map.get("一")));
    }

    @Test
    void 別的執行緒同時修改時走訪不會出錯() throws InterruptedException {
        final SnapshotMultimap<Integer, Integer> map = new SnapshotMultimap<>(LinkedHashMultimap.create());
        for (int i = 0; i < 400; ++i) {
            map.put(i % 4, i);
        }
        final AtomicBoolean stop = new AtomicBoolean();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final List<Thread> readers = new ArrayList<>();
        for (int t = 0; t < 3; ++t) {
            readers.add(Thread.ofPlatform().start(() -> {
                try {
                    while (!stop.get()) {
                        for (int key = 0; key < 5; ++key) {
                            for (final int value : map.get(key)) {
                                assertEquals(key, value % 4 + (value >= 1000 ? 4 - value % 4 : 0));
                            }
                            final int same = key;
                            assertTrue(map.get(key).stream().toList().stream().allMatch(value -> value >= 1000 ? same == 4 : value % 4 == same));
                        }
                        final Collection<Map.Entry<Integer, Integer>> all = new ArrayList<>(map.entries().stream().toList());
                        assertTrue(all.size() >= 400);
                        for (final Map.Entry<Integer, Integer> entry : map.entries()) {
                            assertTrue(entry.getKey() == 4 || entry.getValue() % 4 == entry.getKey());
                        }
                    }
                } catch (final Throwable throwable) {
                    error.set(throwable);
                }
            }));
        }
        // 第 4 種反覆加入、全部移除；其他種類不變
        for (int round = 0; round < 20_000 && error.get() == null; ++round) {
            map.put(4, 1000 + round);
            if (round % 3 == 2) {
                map.get(4).clear();
            }
        }
        stop.set(true);
        for (final Thread reader : readers) {
            reader.join();
        }
        assertNull(error.get());
        assertTrue(map.size() >= 400);
    }
}
