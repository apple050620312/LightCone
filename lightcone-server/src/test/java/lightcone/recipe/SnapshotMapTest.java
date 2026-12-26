package lightcone.recipe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.LinkedHashMultimap;
import com.google.common.collect.SetMultimap;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class SnapshotMapTest {

    private static void assertSame(final Map<Integer, String> expected, final Map<Integer, String> actual) {
        assertEquals(expected, actual);
        assertEquals(expected.size(), actual.size());
        assertEquals(new ArrayList<>(expected.keySet()), new ArrayList<>(actual.keySet()));
        assertEquals(expected.values().stream().toList(), actual.values().stream().toList());
        assertEquals(expected.toString(), actual.toString());
    }

    @Test
    void 隨機操作的結果和LinkedHashMap相同() {
        for (int seed = 0; seed < 200; ++seed) {
            final Random random = new Random(seed);
            final Map<Integer, String> expected = new LinkedHashMap<>();
            final Map<Integer, String> actual = new SnapshotMap<>();
            for (int step = 0; step < 300; ++step) {
                final int key = random.nextInt(20);
                final String value = "值" + step;
                switch (random.nextInt(14)) {
                    case 0, 1, 2, 3 -> assertEquals(expected.put(key, value), actual.put(key, value));
                    case 4, 5 -> assertEquals(expected.remove(key), actual.remove(key));
                    case 6 -> assertEquals(expected.keySet().remove(key), actual.keySet().remove(key));
                    case 7 -> assertEquals(expected.values().removeIf(each -> each.endsWith("7")), actual.values().removeIf(each -> each.endsWith("7")));
                    case 8 -> assertEquals(expected.putIfAbsent(key, value), actual.putIfAbsent(key, value));
                    case 9 -> {
                        expected.replaceAll((each, old) -> each % 3 == 0 ? value : old);
                        actual.replaceAll((each, old) -> each % 3 == 0 ? value : old);
                    }
                    case 10 -> assertEquals(expected.entrySet().removeIf(each -> each.getKey() == key), actual.entrySet().removeIf(each -> each.getKey() == key));
                    case 11 -> {
                        if (random.nextInt(20) == 0) {
                            expected.clear();
                            actual.clear();
                        }
                    }
                    default -> {
                        assertEquals(expected.get(key), actual.get(key));
                        assertEquals(expected.containsKey(key), actual.containsKey(key));
                    }
                }
                if (random.nextInt(4) == 0) {
                    assertSame(expected, actual);
                }
            }
            assertSame(expected, actual);
        }
    }

    @Test
    void 走訪途中修改時看到開始那一刻的內容() {
        final Map<Integer, String> map = new SnapshotMap<>(Map.of(1, "甲"));
        map.put(2, "乙");
        final List<Integer> seen = new ArrayList<>();
        for (final Integer key : map.keySet()) {
            seen.add(key);
            map.remove(2);
            map.put(10 + key, "丙");
        }
        assertEquals(List.of(1, 2), seen);
        assertEquals("[1, 11, 12]", map.keySet().toString());
    }

    @Test
    void 走訪時的刪除與改值會改到現在的內容() {
        final Map<Integer, String> map = new SnapshotMap<>();
        map.put(1, "甲");
        map.put(2, "乙");
        final Iterator<Map.Entry<Integer, String>> entries = map.entrySet().iterator();
        assertThrows(IllegalStateException.class, entries::remove);
        entries.next().setValue("改過");
        assertEquals("改過", map.get(1));
        entries.next();
        entries.remove();
        assertThrows(IllegalStateException.class, entries::remove);
        assertThrows(NoSuchElementException.class, entries::next);
        assertEquals("{1=改過}", map.toString());
        assertNull(map.get(2));
        assertFalse(map.containsKey(2));
    }

    /** 一直加入新的、移除最舊的；任何時候看到的都應該是連續的一段。 */
    @Test
    void 別的執行緒同時修改時看到的是完整的內容() throws InterruptedException {
        final Map<Integer, Integer> map = new SnapshotMap<>();
        final SetMultimap<String, Integer> types = new SnapshotMultimap<>(LinkedHashMultimap.create());
        for (int i = 0; i < 50; ++i) {
            map.put(i, i);
            types.put("合成", i);
        }
        final AtomicBoolean stop = new AtomicBoolean();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final List<Thread> readers = new ArrayList<>();
        final List<Supplier<Stream<Integer>>> views = List.of(
            () -> map.values().stream(),
            () -> map.keySet().stream(),
            () -> map.entrySet().stream().map(Map.Entry::getKey),
            () -> types.get("合成").stream(),
            () -> types.entries().stream().map(Map.Entry::getValue)
        );
        for (final Supplier<Stream<Integer>> view : views) {
            readers.add(Thread.ofPlatform().start(() -> {
                try {
                    while (!stop.get()) {
                        final List<Integer> seen = view.get().toList();
                        assertTrue(seen.size() == 50 || seen.size() == 51, () -> "數量 " + seen.size());
                        for (int i = 1; i < seen.size(); ++i) {
                            assertEquals(seen.get(i - 1) + 1, seen.get(i));
                        }
                    }
                } catch (final Throwable ex) {
                    failure.set(ex);
                }
            }));
        }
        for (int i = 50; i < 100_000; ++i) {
            map.put(i, i);
            types.put("合成", i);
            map.remove(i - 50);
            types.get("合成").remove(i - 50);
        }
        stop.set(true);
        for (final Thread reader : readers) {
            reader.join();
        }
        assertNull(failure.get(), () -> String.valueOf(failure.get()));
    }

    @Test
    void 讀過很多次之後內容仍然跟著修改() {
        final Map<Integer, String> map = new SnapshotMap<>();
        for (int round = 0; round < 5; ++round) {
            map.put(1, "第" + round);
            for (int i = 0; i < 50; ++i) {
                assertEquals("第" + round, map.get(1));
                assertEquals(1, map.size());
            }
        }
    }
}
