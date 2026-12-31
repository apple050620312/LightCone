package lightcone.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import org.bukkit.NamespacedKey;
import org.bukkit.craftbukkit.persistence.CraftPersistentDataContainer;
import org.bukkit.craftbukkit.persistence.CraftPersistentDataTypeRegistry;
import org.bukkit.persistence.PersistentDataType;
import org.junit.jupiter.api.Test;

/** 略過查表的結果，必須和每次都查表相同。 */
class DataKeysTest {

    private static final CraftPersistentDataTypeRegistry REGISTRY = new CraftPersistentDataTypeRegistry();
    private static final NamespacedKey A = new NamespacedKey("plugin", "a");
    private static final NamespacedKey B = new NamespacedKey("plugin", "b");

    @Test
    void 不建立字串也得到相同的位元() {
        final Random random = new Random(7);
        for (int i = 0; i < 20_000; i++) {
            final NamespacedKey key = new NamespacedKey(text(random, 1 + random.nextInt(20)), text(random, 1 + random.nextInt(90)));
            assertEquals(DataKeys.bit(key.toString()), DataKeys.bit(key), key.toString());
            assertEquals(1, Long.bitCount(DataKeys.bit(key)));
        }
    }

    @Test
    void 位元分布平均() {
        final int[] counts = new int[64];
        for (int i = 0; i < 6_400; i++) {
            counts[Long.numberOfTrailingZeros(DataKeys.bit(new NamespacedKey("plugin", "key_" + i)))]++;
        }
        for (final int count : counts) {
            assertTrue(count > 30 && count < 250, "每個位元平均 100 個鍵，有一個是 " + count);
        }
    }

    @Test
    void 沒有的鍵不會查表() throws Exception {
        final CraftPersistentDataContainer container = new CraftPersistentDataContainer(REGISTRY);
        container.set(A, PersistentDataType.BYTE, (byte) 1);
        final Counting counting = new Counting(map(container));
        final Field field = CraftPersistentDataContainer.class.getDeclaredField("customDataTags");
        final sun.misc.Unsafe unsafe = unsafe();
        unsafe.putObject(container, unsafe.objectFieldOffset(field), counting);
        assertFalse(container.has(B));
        assertFalse(container.has(B, PersistentDataType.BYTE));
        assertNull(container.get(B, PersistentDataType.BYTE));
        assertEquals(0, counting.gets);
        assertTrue(container.has(A));
        assertEquals(1, counting.gets);
    }

    @Test
    void 各種寫入方式之後都查得到() throws Exception {
        final Map<String, Tag> tags = Map.of(A.toString(), ByteTag.valueOf((byte) 1));
        final CompoundTag compound = new CompoundTag();
        compound.put(A.toString(), ByteTag.valueOf((byte) 1));

        assertFound(new CraftPersistentDataContainer(tags, REGISTRY));
        CraftPersistentDataContainer container = new CraftPersistentDataContainer(REGISTRY);
        container.set(A, PersistentDataType.BYTE, (byte) 1);
        assertFound(container);
        final byte[] bytes = container.serializeToBytes();
        container = new CraftPersistentDataContainer(REGISTRY);
        container.put(A.toString(), ByteTag.valueOf((byte) 1));
        assertFound(container);
        container = new CraftPersistentDataContainer(REGISTRY);
        container.putAll(tags);
        assertFound(container);
        container = new CraftPersistentDataContainer(REGISTRY);
        container.putAll(compound);
        assertFound(container);
        container = new CraftPersistentDataContainer(REGISTRY);
        container.readFromBytes(bytes, true);
        assertFound(container);
        for (final boolean replace : new boolean[] {true, false}) {
            final CraftPersistentDataContainer copy = new CraftPersistentDataContainer(REGISTRY);
            container.copyTo(copy, replace);
            assertFound(copy);
        }
    }

    @Test
    void 外掛直接改整張表之後仍然查得到() {
        final CraftPersistentDataContainer container = new CraftPersistentDataContainer(REGISTRY);
        final Map<String, Tag> raw = container.getRaw();
        raw.put(A.toString(), ByteTag.valueOf((byte) 1));
        assertFound(container);
        container.clear();
        assertFalse(container.has(A));
        raw.put(A.toString(), ByteTag.valueOf((byte) 1)); // 清空之後，外掛手上的還是同一張表
        assertFound(container);
        container.remove(A);
        raw.put(A.toString(), ByteTag.valueOf((byte) 1));
        assertFound(container);
    }

    /** 有些外掛的函式庫不呼叫 {@code getRaw}，直接用反射拿到表。 */
    @Test
    void 外掛用反射直接寫入之後仍然查得到() throws Exception {
        final Tag one = ByteTag.valueOf((byte) 1);
        final List<Consumer<Map<String, Tag>>> writes = List.of(
            tags -> tags.put(A.toString(), one),
            tags -> tags.putAll(Map.of(A.toString(), one)),
            tags -> tags.putIfAbsent(A.toString(), one),
            tags -> tags.computeIfAbsent(A.toString(), name -> one),
            tags -> tags.compute(A.toString(), (name, tag) -> one),
            tags -> tags.merge(A.toString(), one, (before, after) -> after));
        for (final Consumer<Map<String, Tag>> write : writes) {
            final CraftPersistentDataContainer container = new CraftPersistentDataContainer(REGISTRY);
            assertFalse(container.has(A));
            write.accept(map(container));
            assertFound(container);
        }
    }

    @Test
    void 清空或拿掉之後再放進去仍然查得到() {
        final CraftPersistentDataContainer container = new CraftPersistentDataContainer(REGISTRY);
        container.set(A, PersistentDataType.BYTE, (byte) 1);
        container.set(B, PersistentDataType.BYTE, (byte) 1);
        container.remove(B);
        assertFound(container);
        container.remove(A);
        assertFalse(container.has(A));
        container.set(A, PersistentDataType.BYTE, (byte) 1);
        assertFound(container);
        container.clear();
        assertFalse(container.has(A));
        container.set(A, PersistentDataType.BYTE, (byte) 1);
        assertFound(container);
    }

    /** 外掛從好幾條執行緒寫入時，位元一個都不可以漏。 */
    @Test
    void 好幾條執行緒同時寫入也不會漏掉() throws Exception {
        try (final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            for (int round = 0; round < 20_000; round++) {
                final KeyedTags tags = new KeyedTags();
                final java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(4);
                final List<java.util.concurrent.Future<?>> writers = new java.util.ArrayList<>();
                for (int thread = 0; thread < 4; thread++) {
                    final int id = thread;
                    writers.add(pool.submit(() -> {
                        start.await();
                        for (int i = 0; i < 16; i++) tags.adding(1L << (i * 4 + id));
                        return null;
                    }));
                }
                for (final java.util.concurrent.Future<?> writer : writers) writer.get();
                assertEquals(-1L, tags.keys(), "第 " + round + " 輪");
            }
        }
    }

    @Test
    void 型別不同時的結果和原本相同() {
        final CraftPersistentDataContainer container = new CraftPersistentDataContainer(REGISTRY);
        container.put(A.toString(), StringTag.valueOf("x"));
        assertTrue(container.has(A));
        assertFalse(container.has(A, PersistentDataType.BYTE));
        assertEquals("x", container.get(A, PersistentDataType.STRING));
    }

    /** 隨機操作，每一步都和一張普通的表比對。 */
    @Test
    void 任意順序的操作都和直接查表相同() {
        for (int seed = 0; seed < 300; seed++) {
            final Random random = new Random(seed);
            final CraftPersistentDataContainer container = new CraftPersistentDataContainer(REGISTRY);
            final Map<String, Tag> expected = new HashMap<>();
            Map<String, Tag> raw = null;
            for (int step = 0; step < 120; step++) {
                final NamespacedKey key = new NamespacedKey("p" + random.nextInt(3), "k" + random.nextInt(40));
                final Tag tag = StringTag.valueOf("v" + step);
                switch (random.nextInt(12)) {
                    case 0, 1, 2 -> { container.set(key, PersistentDataType.STRING, "v" + step); expected.put(key.toString(), tag); }
                    case 3, 4, 5 -> { container.remove(key); expected.remove(key.toString()); }
                    case 6 -> { container.put(key.toString(), tag); expected.put(key.toString(), tag); }
                    case 7 -> { container.putAll(Map.of(key.toString(), tag)); expected.put(key.toString(), tag); }
                    case 8 -> { if (random.nextInt(4) == 0) { container.clear(); expected.clear(); } }
                    case 9 -> { if (seed % 3 == 0 && random.nextInt(10) == 0) raw = container.getRaw(); }
                    case 10 -> { if (raw != null) { raw.put(key.toString(), tag); expected.put(key.toString(), tag); } }
                    default -> {
                        final CraftPersistentDataContainer other = new CraftPersistentDataContainer(REGISTRY);
                        other.put(key.toString(), tag);
                        final boolean replace = random.nextBoolean();
                        other.copyTo(container, replace);
                        if (replace) expected.put(key.toString(), tag); else expected.putIfAbsent(key.toString(), tag);
                    }
                }
                for (int p = 0; p < 3; p++) {
                    for (int k = 0; k < 40; k++) {
                        final NamespacedKey probe = new NamespacedKey("p" + p, "k" + k);
                        assertEquals(expected.containsKey(probe.toString()), container.has(probe), "種子 " + seed + " 第 " + step + " 步 " + probe);
                    }
                }
                assertEquals(expected.keySet().size(), container.getSize());
            }
        }
    }

    private static void assertFound(final CraftPersistentDataContainer container) {
        assertTrue(container.has(A));
        assertTrue(container.has(A, PersistentDataType.BYTE));
        assertNotNull(container.get(A, PersistentDataType.BYTE));
        assertEquals((byte) 1, container.getOrDefault(A, PersistentDataType.BYTE, (byte) 9));
        assertFalse(container.has(B));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Tag> map(final CraftPersistentDataContainer container) throws Exception {
        final Field field = CraftPersistentDataContainer.class.getDeclaredField("customDataTags");
        field.setAccessible(true);
        return (Map<String, Tag>) field.get(container);
    }

    private static sun.misc.Unsafe unsafe() throws Exception {
        final Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (sun.misc.Unsafe) field.get(null);
    }

    private static String text(final Random random, final int length) {
        final String letters = "abcdefghijklmnopqrstuvwxyz0123456789_-";
        final StringBuilder text = new StringBuilder();
        for (int i = 0; i < length; i++) {
            text.append(letters.charAt(random.nextInt(letters.length())));
        }
        return text.toString();
    }

    private static final class Counting extends KeyedTags {
        private int gets;

        private Counting(final Map<String, Tag> tags) {
            this.putAll(tags);
        }

        @Override
        public Tag get(final Object key) {
            this.gets++;
            return super.get(key);
        }
    }
}
