package lightcone.entity;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.entity.InsideBlockEffectType;
import net.minecraft.world.entity.item.ItemEntity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlockEffectsTest {

    private static Entity entity;

    @BeforeAll
    static void create() throws ReflectiveOperationException {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        entity = (Entity)((Unsafe)field.get(null)).allocateInstance(ItemEntity.class);
    }

    /** 對照：照原版的順序，每一步依效果種類排出「之前、本身、之後」。 */
    private static final class Expected {
        private final Map<InsideBlockEffectType, List<String>> before = new EnumMap<>(InsideBlockEffectType.class);
        private final Map<InsideBlockEffectType, List<String>> after = new EnumMap<>(InsideBlockEffectType.class);
        private final List<String> all = new ArrayList<>();
        private int step = -1;

        void step(final int next) {
            if (this.step != next) {
                this.step = next;
                this.flush();
            }
        }

        void flush() {
            for (final InsideBlockEffectType type : InsideBlockEffectType.values()) {
                this.all.addAll(this.before.getOrDefault(type, List.of()));
                this.all.addAll(this.after.getOrDefault(type, List.of()));
            }
            this.before.clear();
            this.after.clear();
        }
    }

    @Test
    void 有沒有記錄效果都照原版的順序執行() {
        final Random random = new Random(26);
        final InsideBlockEffectType[] types = InsideBlockEffectType.values();
        final InsideBlockEffectApplier.StepBasedCollector collector = new InsideBlockEffectApplier.StepBasedCollector(); // 同一個一直重複使用，和實體一樣
        int executed = 0;
        for (int round = 0; round < 20_000; ++round) {
            final Expected expected = new Expected();
            final List<String> actual = new ArrayList<>();
            int step = 0;
            for (int i = 0, count = random.nextInt(8); i < count; ++i) {
                if (random.nextInt(3) == 0) {
                    ++step;
                }
                collector.advanceStep(step, BlockPos.ZERO);
                expected.step(step);
                if (random.nextInt(3) != 0) { // 大部分的方塊沒有效果
                    continue;
                }
                final InsideBlockEffectType type = types[random.nextInt(types.length)];
                final boolean first = random.nextBoolean();
                final String name = round + "-" + i;
                final Consumer<Entity> effect = target -> actual.add(name);
                (first ? expected.before : expected.after).computeIfAbsent(type, key -> new ArrayList<>()).add(name);
                if (first) {
                    collector.runBefore(type, effect);
                } else {
                    collector.runAfter(type, effect);
                }
            }
            expected.flush();
            collector.applyAndClear(entity);
            assertEquals(expected.all, actual);
            executed += actual.size();
        }
        assertTrue(executed > 10_000, "執行了 " + executed + " 個效果");
    }
}
