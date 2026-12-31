package lightcone.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.mojang.datafixers.util.Pair;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.memory.MemoryMap;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemorySlot;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.ai.sensing.SensorType;
import net.minecraft.world.entity.schedule.Activity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 外掛用反射直接改 Brain 的集合時，也必須馬上生效。 */
class BrainEditsTest {

    @BeforeAll
    static void prepare() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void 從行為清單移除後不再執行() throws Exception {
        final Brain<LivingEntity> brain = new Brain<>();
        final Always first = new Always();
        final Always second = new Always();
        add(brain, first, second);
        assertEquals(List.of(first, second), brain.getRunningBehaviors());
        behaviors(brain).forEach((priority, byActivity) -> byActivity.forEach((activity, set) -> set.removeIf(behavior -> behavior == first)));
        assertEquals(List.of(second), brain.getRunningBehaviors());
    }

    @Test
    void 每一種改法都會生效() throws Exception {
        final List<Consumer<Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>>>> edits = List.of(
            map -> map.remove(0),
            map -> map.clear(),
            map -> map.values().removeIf(byActivity -> true),
            map -> map.keySet().remove(0),
            map -> map.get(0).clear(),
            map -> map.get(0).remove(Activity.CORE),
            map -> map.get(0).get(Activity.CORE).clear(),
            map -> map.get(0).get(Activity.CORE).removeAll(Set.copyOf(map.get(0).get(Activity.CORE))),
            map -> map.get(0).get(Activity.CORE).retainAll(Set.of()),
            map -> ((LinkedHashSet<?>) map.get(0).get(Activity.CORE)).removeFirst(),
            map -> ((LinkedHashSet<?>) map.get(0).get(Activity.CORE)).removeLast(),
            map -> map.get(0).put(Activity.CORE, new LinkedHashSet<>()),
            map -> map.get(0).replaceAll((activity, set) -> new LinkedHashSet<>()),
            map -> map.get(0).entrySet().iterator().next().setValue(new LinkedHashSet<>()),
            map -> map.get(0).get(Activity.CORE).add(new Always()),
            map -> ((LinkedHashSet<BehaviorControl<? super LivingEntity>>) map.get(0).get(Activity.CORE)).addFirst(new Always()),
            map -> ((LinkedHashSet<BehaviorControl<? super LivingEntity>>) map.get(0).get(Activity.CORE)).addLast(new Always()),
            map -> map.put(-5, new HashMap<>(Map.of(Activity.IDLE, new LinkedHashSet<>(List.of(new Always()))))));
        for (int i = 0; i < edits.size(); i++) {
            final Brain<LivingEntity> brain = new Brain<>();
            add(brain, new Always(), new Always());
            assertEquals(walk(brain), brain.getRunningBehaviors());
            final List<?> before = brain.getRunningBehaviors();
            edits.get(i).accept(behaviors(brain));
            assertEquals(walk(brain), brain.getRunningBehaviors(), "第 " + i + " 種");
            assertNotEquals(before, brain.getRunningBehaviors(), "第 " + i + " 種應該有改變");
        }
    }

    @Test
    void 外掛放進自己的集合之後再改也會生效() throws Exception {
        final Brain<LivingEntity> brain = new Brain<>();
        add(brain, new Always());
        final Set<BehaviorControl<? super LivingEntity>> own = new LinkedHashSet<>();
        behaviors(brain).get(0).put(Activity.CORE, own);
        assertEquals(List.of(), brain.getRunningBehaviors());
        final Always later = new Always();
        own.add(later);
        assertEquals(List.of(later), brain.getRunningBehaviors());
        own.clear();
        assertEquals(List.of(), brain.getRunningBehaviors());
    }

    @Test
    void 整份清單換掉也會生效() throws Exception {
        final Brain<LivingEntity> brain = new Brain<>();
        add(brain, new Always());
        assertEquals(1, brain.getRunningBehaviors().size());
        final Always other = new Always();
        field("availableBehaviorsByPriority").set(brain, new TreeMap<>(Map.of(1, new HashMap<>(Map.of(Activity.CORE, new LinkedHashSet<>(List.of(other)))))));
        assertEquals(List.of(other), brain.getRunningBehaviors());
    }

    @Test
    void 感測器增減也會生效() throws Exception {
        final Brain<LivingEntity> brain = new Brain<LivingEntity>(List.of(), List.of(SensorType.NEAREST_PLAYERS, SensorType.HURT_BY), List.of(), MemoryMap.EMPTY, RandomSource.create(1L)) {};
        final Map<?, ?> sensors = (Map<?, ?>) field("sensors").get(brain);
        assertEquals(List.copyOf(sensors.values()), sensors(brain));
        assertEquals(2, sensors(brain).size());
        sensors.remove(SensorType.NEAREST_PLAYERS);
        assertEquals(1, sensors(brain).size());
        assertEquals(List.copyOf(sensors.values()), sensors(brain));
        sensors.values().clear();
        assertEquals(List.of(), sensors(brain));
    }

    @Test
    @SuppressWarnings("unchecked")
    void 記憶清單增減也會生效() throws Exception {
        final MemoryModuleType<Integer> kept = new MemoryModuleType<>(Optional.empty());
        final MemoryModuleType<Integer> removed = new MemoryModuleType<>(Optional.empty());
        final Brain<LivingEntity> brain = brain(kept, removed);
        brain.setMemory(kept, 1);
        brain.setMemory(removed, 2);
        final Map<MemoryModuleType<?>, MemorySlot<?>> memories = (Map<MemoryModuleType<?>, MemorySlot<?>>) field("memories").get(brain);
        memories.remove(removed);
        assertNull(brain.getMemoryInternal(removed));
        assertFalse(brain.checkMemory(removed, MemoryStatus.REGISTERED));
        assertEquals(Optional.of(1), brain.getMemory(kept));
        assertTrue(brain.hasMemoryValue(kept));
        // 從別的生物拿來的
        final Brain<LivingEntity> other = brain(kept, removed);
        final MemorySlot<Integer> slot = (MemorySlot<Integer>) ((Map<?, ?>) field("memories").get(other)).get(removed);
        slot.set(7);
        memories.put(removed, slot);
        assertEquals(Optional.of(7), brain.getMemory(removed));
        assertTrue(brain.checkMemory(removed, MemoryStatus.VALUE_PRESENT));
        assertEquals(0L, brain.lightcone$memoryBit(removed), "位元屬於別的生物");
        assertNotEquals(0L, brain.lightcone$memoryBit(kept));
    }

    @Test
    void 記憶與感測器整份換掉也會生效() throws Exception {
        final MemoryModuleType<Integer> type = new MemoryModuleType<>(Optional.empty());
        final Brain<LivingEntity> brain = brain(type);
        assertTrue(brain.checkMemory(type, MemoryStatus.REGISTERED));
        field("memories").set(brain, new HashMap<>());
        assertFalse(brain.checkMemory(type, MemoryStatus.REGISTERED));

        final Brain<LivingEntity> sensing = new Brain<LivingEntity>(List.of(), List.of(SensorType.NEAREST_PLAYERS), List.of(), MemoryMap.EMPTY, RandomSource.create(1L)) {};
        assertEquals(1, sensors(sensing).size());
        final Map<Object, Object> own = new LinkedHashMap<>();
        field("sensors").set(sensing, own);
        assertEquals(List.of(), sensors(sensing));
        own.put(SensorType.HURT_BY, SensorType.HURT_BY.create());
        assertEquals(List.copyOf(own.values()), sensors(sensing));
    }

    @Test
    void 拿掉記憶再登記新的時不共用位元() throws Exception {
        final MemoryModuleType<Integer> first = new MemoryModuleType<>(Optional.empty());
        final MemoryModuleType<Integer> kept = new MemoryModuleType<>(Optional.empty());
        final MemoryModuleType<Integer> later = new MemoryModuleType<>(Optional.empty());
        final Brain<LivingEntity> brain = brain(first, kept);
        ((Map<?, ?>) field("memories").get(brain)).remove(first);
        final Method register = Brain.class.getDeclaredMethod("registerMemory", MemoryModuleType.class);
        register.setAccessible(true);
        register.invoke(brain, later);
        brain.setMemory(kept, 1);
        brain.eraseMemory(later);
        assertNotEquals(brain.lightcone$memoryBit(kept), brain.lightcone$memoryBit(later));
        assertNotEquals(0L, brain.lightcone$presentMemories & brain.lightcone$memoryBit(kept));
    }

    /** 不會通知的集合不能用攤平的清單，但也不必每次重做一份。 */
    @Test
    void 換上一般的集合之後照原本的方式走訪() throws Exception {
        final Brain<LivingEntity> brain = new Brain<>();
        add(brain, new Always(), new Always());
        behaviors(brain).put(0, new HashMap<>(behaviors(brain).get(0)));
        assertEquals(walk(brain), brain.getRunningBehaviors());
        final Object steps = field("lightcone$steps").get(brain);
        assertEquals(walk(brain), brain.getRunningBehaviors());
        assertSame(steps, field("lightcone$steps").get(brain));
    }

    @SafeVarargs
    private static Brain<LivingEntity> brain(final MemoryModuleType<Integer>... types) {
        return new Brain<LivingEntity>(List.of(types), List.of(), List.of(), MemoryMap.EMPTY, RandomSource.create(1L)) {};
    }

    /** 照原本的方式走訪。 */
    private static List<Object> walk(final Brain<LivingEntity> brain) throws Exception {
        final List<Object> all = new ArrayList<>();
        behaviors(brain).values().forEach(byActivity -> byActivity.values().forEach(all::addAll));
        return all;
    }

    private static List<Object> sensors(final Brain<?> brain) throws Exception {
        final Method method = Brain.class.getDeclaredMethod("lightcone$sensors");
        method.setAccessible(true);
        return List.of((Object[]) method.invoke(brain));
    }

    private static Field field(final String name) throws Exception {
        final Field field = Brain.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void add(final Brain<LivingEntity> brain, final Always... behaviors) {
        final ImmutableList.Builder<Pair<Integer, BehaviorControl<? super LivingEntity>>> pairs = ImmutableList.builder();
        for (int i = 0; i < behaviors.length; i++) {
            pairs.add(Pair.of(i, behaviors[i]));
        }
        brain.addActivity(Activity.CORE, pairs.build(), ImmutableSet.of(), ImmutableSet.of());
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>> behaviors(final Brain<LivingEntity> brain) throws Exception {
        return (Map<Integer, Map<Activity, Set<BehaviorControl<? super LivingEntity>>>>) field("availableBehaviorsByPriority").get(brain);
    }

    /** 一直在執行的行為。 */
    private static final class Always implements BehaviorControl<LivingEntity> {

        @Override
        public Behavior.Status getStatus() {
            return Behavior.Status.RUNNING;
        }

        @Override
        public Set<MemoryModuleType<?>> getRequiredMemories() {
            return Set.of();
        }

        @Override
        public boolean tryStart(final ServerLevel level, final LivingEntity body, final long timestamp) {
            return false;
        }

        @Override
        public void tickOrStop(final ServerLevel level, final LivingEntity body, final long timestamp) {}

        @Override
        public void doStop(final ServerLevel level, final LivingEntity body, final long timestamp) {}

        @Override
        public String debugString() {
            return "always";
        }
    }
}
