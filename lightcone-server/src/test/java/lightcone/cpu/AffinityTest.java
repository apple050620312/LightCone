package lightcone.cpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.IntStream;
import lightcone.cpu.BindingLayout.Range;
import lightcone.cpu.CpuAffinity.Mode;
import lightcone.cpu.CpuTopology.Core;
import lightcone.cpu.ThreadTimes.Kind;
import lightcone.cpu.ThreadTimes.Times;
import lightcone.cpu.ThreadTimes.Tracked;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

final class AffinityTest {

    private static final long SECOND = 1_000_000_000L;

    /** 7950X：兩組 L3，各 8 顆核心，兄弟相差 16。 */
    private static CpuTopology machine() {
        return new CpuTopology(IntStream.range(0, 16).mapToObj(i -> new Core(List.of(i, i + 16), i / 8 * 8, 0)).toList());
    }

    private static BitSet cpus(final int... cpus) {
        final BitSet ret = new BitSet();
        for (final int cpu : cpus) {
            ret.set(cpu);
        }
        return ret;
    }

    private static final class FakeSystem implements ThreadBinder {
        final Map<Long, BitSet> masks = new HashMap<>();
        final Map<Long, Tracked> tracked = new HashMap<>();
        final Map<Long, Times> times = new HashMap<>();
        final List<String> log = new ArrayList<>();
        BitSet allowed;
        boolean denied;
        long vanishing = -1L;

        @Override
        public BitSet get(final long thread) throws IOException {
            if (thread == this.vanishing) {
                this.tracked.remove(thread);
            }
            final BitSet mask = this.masks.get(thread);
            if (mask == null) {
                throw new IOException("沒有這條執行緒");
            }
            return (BitSet)mask.clone();
        }

        @Override
        public void set(final long thread, final BitSet cpus) throws IOException {
            if (this.denied) {
                throw new IOException("錯誤碼 1");
            }
            this.get(thread);
            final BitSet mask = (BitSet)cpus.clone();
            mask.and(this.allowed);
            this.masks.put(thread, mask);
        }

        void spawn(final long thread, final Long parent, final Tracked as) {
            this.masks.put(thread, (BitSet)(parent == null ? this.allowed : this.masks.get(parent)).clone());
            if (as != null) {
                this.tracked.put(thread, as);
                this.times.put(thread, new Times(0L, 0L));
            }
        }

        void await(final long thread, final double seconds) {
            this.times.compute(thread, (key, old) -> new Times(old.runNanos(), old.waitNanos() + (long)(seconds * SECOND)));
        }

        AffinityGuard guard(final BindingLayout layout) {
            return new AffinityGuard(layout, (BitSet)this.allowed.clone(), this, () -> Map.copyOf(this.tracked), () -> (Collection<Long>)List.copyOf(this.masks.keySet()), this.times::get, this.log::add);
        }
    }

    private static FakeSystem system() {
        final FakeSystem system = new FakeSystem();
        system.allowed = new BitSet();
        system.allowed.set(0, 32);
        for (int i = 0; i < 4; ++i) {
            system.spawn(100L + i, null, new Tracked(Kind.REGION, i));
            system.spawn(200L + i, null, new Tracked(Kind.HELPER, i));
        }
        system.spawn(1L, null, null);
        return system;
    }

    @Test
    void 核心模式前面幾條各用一顆而且兩組輪流() {
        final BindingLayout layout = BindingLayout.create(machine(), Range.CORE, 24);
        assertEquals(16, new HashSet<>(layout.regionCores().subList(0, 16)).size());
        assertEquals(cpus(0, 16), layout.regionMasks().get(0));
        assertEquals(cpus(8, 24), layout.regionMasks().get(1));
        assertEquals(cpus(1, 17), layout.regionMasks().get(2));
        assertEquals(layout.regionCores().get(0), layout.regionCores().get(16));
        assertEquals(12, layout.regionGroups().stream().filter(group -> group == 0).count());
    }

    @Test
    void 快取模式主執行緒和幫手使用同一組() {
        final BindingLayout layout = BindingLayout.create(machine(), Range.L3, 24);
        final BitSet first = new BitSet();
        first.set(0, 8);
        first.set(16, 24);
        assertEquals(first, layout.regionMasks().get(0));
        for (int i = 0; i < 24; ++i) {
            assertEquals(layout.groupMasks().get(layout.regionGroups().get(i)), layout.mask(new Tracked(Kind.REGION, i)));
            assertEquals(layout.groupMasks().get(layout.helperGroup(i)), layout.mask(new Tracked(Kind.HELPER, i)));
        }
        assertEquals(24, new HashSet<>(layout.regionCores()).size());
    }

    @Test
    void 任何核心分布都只使用允許的處理器() {
        for (long seed = 0L; seed < 2000L; ++seed) {
            final Random random = new Random(seed);
            final BitSet allowed = new BitSet();
            final List<Core> cores = new ArrayList<>();
            final int caches = 1 + random.nextInt(4);
            for (int i = 0, cpu = random.nextInt(8); i < 1 + random.nextInt(24); ++i) {
                final List<Integer> own = new ArrayList<>(List.of(cpu++));
                if (random.nextBoolean()) {
                    own.add(cpu++);
                }
                cpu += random.nextInt(3);
                own.forEach(allowed::set);
                cores.add(new Core(own, random.nextInt(caches), 0));
            }
            final int threads = 1 + random.nextInt(40);
            for (final Range range : Range.values()) {
                final BindingLayout layout = BindingLayout.create(new CpuTopology(cores), range, threads);
                assertEquals(threads, layout.regionMasks().size());
                final BitSet used = new BitSet();
                for (int i = 0; i < threads; ++i) {
                    final BitSet mask = layout.regionMasks().get(i);
                    assertFalse(mask.isEmpty());
                    used.or(mask);
                    final BitSet outside = (BitSet)mask.clone();
                    outside.andNot(layout.groupMasks().get(layout.regionGroups().get(i)));
                    assertTrue(outside.isEmpty(), "幫手和主執行緒不在同一組");
                }
                used.andNot(allowed);
                assertTrue(used.isEmpty(), "seed " + seed);
                if (range == Range.CORE) {
                    assertEquals(Math.min(threads, cores.size()), new HashSet<>(layout.regionCores()).size(), "seed " + seed + " 還有沒用到的核心卻共用");
                }
            }
        }
    }

    @Test
    void 不適合的環境說明原因() {
        final CpuTopology machine = machine();
        assertNull(CpuAffinity.refusal(Mode.AUTO, "Linux", "flags\t\t: fpu sse\n", machine));
        assertNull(CpuAffinity.refusal(Mode.CORE, "Linux", "", machine));
        assertNotNull(CpuAffinity.refusal(Mode.CORE, "Windows 10", "", machine));
        assertNotNull(CpuAffinity.refusal(Mode.CORE, "Linux", "processor : 0\nflags\t\t: fpu hypervisor\n", machine));
        assertNotNull(CpuAffinity.refusal(Mode.CORE, "Linux", "", null));
        final CpuTopology single = new CpuTopology(machine.cores().subList(0, 8));
        assertNotNull(CpuAffinity.refusal(Mode.L3, "Linux", "", single));
        assertNotNull(CpuAffinity.refusal(Mode.AUTO, "Linux", "", single));
        assertNull(CpuAffinity.refusal(Mode.CORE, "Linux", "", single));
        assertNotNull(CpuAffinity.refusal(Mode.CORE, "Linux", "", new CpuTopology(List.of(new Core(List.of(0), CpuTopology.UNKNOWN, 0)))));
    }

    @Test
    void 從區域執行緒建立的新執行緒會拿回全部的處理器() {
        final FakeSystem system = system();
        system.spawn(50L, null, null);
        system.masks.put(50L, cpus(0, 16)); // 之前就自己選好的
        final BindingLayout layout = BindingLayout.create(machine(), Range.CORE, 4);
        final AffinityGuard guard = system.guard(layout);
        guard.step(SECOND);
        assertEquals(cpus(0, 16), system.masks.get(100L));
        assertEquals(layout.groupMasks().get(0), system.masks.get(200L));
        assertEquals(system.allowed, system.masks.get(1L));

        system.spawn(300L, 100L, null);
        system.spawn(301L, 201L, null);
        system.spawn(302L, null, null);
        system.masks.put(302L, cpus(5)); // 外掛自己綁的，不是繼承
        guard.step(SECOND);
        assertEquals(system.allowed, system.masks.get(300L));
        assertEquals(system.allowed, system.masks.get(301L));
        assertEquals(cpus(5), system.masks.get(302L));
        assertEquals(cpus(0, 16), system.masks.get(50L));
        assertEquals(cpus(0, 16), system.masks.get(100L), "區域執行緒自己仍然綁定");

        system.spawn(303L, 100L, null);
        guard.close();
        for (final long thread : new long[] {100L, 103L, 200L, 303L}) {
            assertEquals(system.allowed, system.masks.get(thread), "停止時全部還原");
        }
        guard.step(SECOND);
        assertEquals(system.allowed, system.masks.get(100L), "關閉後不再綁定");
    }

    @Test
    void 一直等不到處理器就解除並在冷卻後再試() {
        final FakeSystem system = system();
        final AffinityGuard guard = system.guard(BindingLayout.create(machine(), Range.CORE, 4));
        guard.step(SECOND);
        for (int i = 0; i < 50; ++i) {
            system.await(101L, i % 3 == 0 ? 0.0 : 0.9); // 短暫的尖峰不算
            system.await(102L, 0.05);
            guard.step(SECOND);
            assertTrue(guard.isActive());
        }
        system.await(101L, 0.0);
        guard.step(SECOND);
        int cooldown = WaitWatch.FIRST_COOLDOWN;
        for (int attempt = 0; attempt < 7; ++attempt) {
            for (int i = 0; i < WaitWatch.HIGH_ROUNDS; ++i) {
                assertTrue(guard.isActive());
                system.await(101L, 0.4);
                guard.step(SECOND);
            }
            assertFalse(guard.isActive());
            assertEquals(system.allowed, system.masks.get(100L));
            assertTrue(guard.releasedBecause().contains("40%"), guard.releasedBecause());
            for (int i = 1; i < cooldown; ++i) {
                guard.step(SECOND);
                assertFalse(guard.isActive());
            }
            guard.step(SECOND);
            assertTrue(guard.isActive());
            assertEquals(cpus(0, 16), system.masks.get(100L));
            cooldown = Math.min(WaitWatch.MAX_COOLDOWN, cooldown * 2);
        }
        assertEquals(14, system.log.size(), "每次解除與重試各一行");
    }

    @Test
    void 不允許設定時停用而且只記錄一次() {
        final FakeSystem denied = system();
        denied.denied = true;
        final AffinityGuard guard = denied.guard(BindingLayout.create(machine(), Range.L3, 4));
        for (int i = 0; i < 200; ++i) {
            guard.step(SECOND);
        }
        assertFalse(guard.isActive());
        assertEquals(1, denied.log.size());

        final FakeSystem shrunk = system();
        final AffinityGuard other = shrunk.guard(BindingLayout.create(machine(), Range.L3, 4));
        shrunk.allowed.clear(0, 4); // 執行中被縮小
        other.step(SECOND);
        assertFalse(other.isActive());
        assertEquals(1, shrunk.log.size());
    }

    @Test
    void 執行中改變可用的處理器就停用而且不還原成舊的範圍() {
        for (final boolean mainKnown : new boolean[] {true, false}) {
            final FakeSystem system = system();
            if (mainKnown) {
                system.spawn(ProcessHandle.current().pid(), null, null);
            }
            final AffinityGuard guard = system.guard(BindingLayout.create(machine(), Range.L3, 4));
            assertFalse(guard.hasBound());
            guard.step(SECOND);
            assertTrue(guard.isActive() && guard.hasBound());
            system.allowed.set(32, 64); // 系統把每條執行緒都換成新的範圍
            system.masks.replaceAll((thread, mask) -> (BitSet)system.allowed.clone());
            for (int i = 0; i < 100; ++i) {
                guard.step(SECOND);
            }
            assertFalse(guard.isActive());
            assertEquals(1, system.log.size());
            guard.close();
            system.masks.values().forEach(mask -> assertEquals(system.allowed, mask));
        }
        // 只有最初的執行緒看得出改變，其他仍是我們設定的範圍
        final FakeSystem system = system();
        final long main = ProcessHandle.current().pid();
        system.spawn(main, null, null);
        final AffinityGuard guard = system.guard(BindingLayout.create(machine(), Range.L3, 4));
        guard.step(SECOND);
        system.allowed.set(32, 64);
        system.masks.put(main, (BitSet)system.allowed.clone());
        guard.step(SECOND);
        assertFalse(guard.isActive());
        assertEquals(system.allowed, system.masks.get(100L), "還原成新的範圍");
    }

    @Test
    void 重新載入設定後另外建立的執行緒不綁定() {
        final FakeSystem system = system();
        final BindingLayout layout = BindingLayout.create(machine(), Range.L3, 4);
        final AffinityGuard guard = system.guard(layout);
        guard.step(SECOND);
        assertEquals(-1, layout.regionGroup(4));
        for (int i = 4; i < 8; ++i) {
            system.spawn(100L + i, 100L, new Tracked(Kind.REGION, i)); // 由綁定的執行緒建立
        }
        guard.step(SECOND);
        guard.step(SECOND);
        assertTrue(guard.isActive());
        assertEquals(system.allowed, system.masks.get(104L));
        assertEquals(layout.regionMasks().get(0), system.masks.get(100L));
        assertEquals(1, system.log.size(), "只說明一次");
    }

    @Test
    void 剛好結束的執行緒不算失敗() {
        final FakeSystem system = system();
        final AffinityGuard guard = system.guard(BindingLayout.create(machine(), Range.L3, 4));
        system.masks.remove(1L);
        system.tracked.remove(103L);
        system.masks.remove(103L);
        guard.step(SECOND);
        system.vanishing = 104L; // 還沒綁定，看到名單之後才結束
        system.tracked.put(104L, new Tracked(Kind.REGION, 3));
        guard.step(SECOND);
        assertTrue(guard.isActive());
        assertTrue(system.log.isEmpty());
    }

    static final class Example {
        static int ask() {
            return Runtime.getRuntime().availableProcessors();
        }
    }

    @Test
    void 改寫外掛詢問處理器數的呼叫() throws IOException {
        final byte[] original;
        try (var stream = AffinityTest.class.getResourceAsStream("AffinityTest$Example.class")) {
            original = stream.readAllBytes();
        }
        assertSame(original, ProcessorCalls.rewrite(original), "沒有綁定時不改");
        final List<String> calls = new ArrayList<>();
        new ClassReader(ProcessorCalls.redirect(original)).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(final int access, final String name, final String descriptor, final String signature, final String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(final int opcode, final String owner, final String name, final String descriptor, final boolean isInterface) {
                        calls.add(owner + "." + name);
                    }
                };
            }
        }, 0);
        assertTrue(calls.contains("lightcone/cpu/CpuAffinity.availableProcessors"));
        assertFalse(calls.contains("java/lang/Runtime.availableProcessors"));
    }
}
