package lightcone.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import net.minecraft.SharedConstants;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.monster.Silverfish;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import sun.misc.Unsafe;

/** 生物自己記住的生命值，必須和同步給玩家的那一份永遠相同。 */
class HealthItemTest {

    private static Unsafe unsafe;
    private Silverfish mob;
    private SynchedEntityData data;

    @BeforeAll
    static void bootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        unsafe = (Unsafe)field.get(null);
    }

    /** 照 {@code Entity} 建構子的順序建立同步資料，不需要世界。 */
    private static Silverfish create() throws Exception {
        final Silverfish mob = (Silverfish)unsafe.allocateInstance(Silverfish.class);
        unsafe.putObject(mob, unsafe.objectFieldOffset(Entity.class.getDeclaredField("entityData")), build(mob));
        return mob;
    }

    private static SynchedEntityData build(final Silverfish mob) throws Exception {
        final SynchedEntityData.Builder builder = new SynchedEntityData.Builder(mob);
        define(builder, "DATA_SHARED_FLAGS_ID", (byte)0);
        define(builder, "DATA_AIR_SUPPLY_ID", 300);
        define(builder, "DATA_CUSTOM_NAME_VISIBLE", false);
        define(builder, "DATA_CUSTOM_NAME", Optional.empty());
        define(builder, "DATA_SILENT", false);
        define(builder, "DATA_NO_GRAVITY", false);
        define(builder, "DATA_POSE", Pose.STANDING);
        define(builder, "DATA_TICKS_FROZEN", 0);
        Class<?> type = Silverfish.class;
        Method method = null;
        for (; method == null; type = type.getSuperclass()) {
            for (final Method each : type.getDeclaredMethods()) {
                if (each.getName().equals("defineSynchedData") && !each.isBridge()) {
                    method = each;
                }
            }
        }
        method.setAccessible(true);
        method.invoke(mob, builder);
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static <T> void define(final SynchedEntityData.Builder builder, final String name, final T value) throws Exception {
        final Field field = Entity.class.getDeclaredField(name);
        field.setAccessible(true);
        builder.define((EntityDataAccessor<T>)field.get(null), value);
    }

    @BeforeEach
    void setup() throws Exception {
        this.mob = create();
        this.data = this.mob.getEntityData();
    }

    private void assertHealth(final float expected) {
        assertEquals(expected, this.data.get(LivingEntity.DATA_HEALTH_ID));
        assertEquals(expected, this.mob.getHealth());
        assertEquals(expected, this.mob.lightcone$health);
    }

    @Test
    void 剛建立時就相同() {
        this.assertHealth(1.0F);
        assertTrue(this.mob.isAlive());
    }

    @Test
    void 改變生命值之後相同() {
        this.data.set(LivingEntity.DATA_HEALTH_ID, 7.5F);
        this.assertHealth(7.5F);
        this.data.set(LivingEntity.DATA_HEALTH_ID, 7.5F, true);
        this.assertHealth(7.5F);
        this.data.set(LivingEntity.DATA_HEALTH_ID, 0.0F);
        this.assertHealth(0.0F);
        assertFalse(this.mob.isAlive());
        assertTrue(this.mob.isDeadOrDying());
    }

    @Test
    void 直接改那一格或整批套用時也相同() {
        this.data.getItem(LivingEntity.DATA_HEALTH_ID).setValue(3.0F);
        this.assertHealth(3.0F);
        this.data.assignValues(List.of(SynchedEntityData.DataValue.create(LivingEntity.DATA_HEALTH_ID, 12.0F)));
        this.assertHealth(12.0F);
    }

    @Test
    void 不影響同步給玩家的內容() {
        assertEquals(1, this.data.packAll().stream().filter(value -> value.id() == LivingEntity.DATA_HEALTH_ID.id()).count());
        assertTrue(this.data.getItem(LivingEntity.DATA_HEALTH_ID).isSetToDefault());
        assertEquals(null, this.data.packDirty());
        this.data.set(LivingEntity.DATA_HEALTH_ID, 5.0F);
        final List<SynchedEntityData.DataValue<?>> dirty = this.data.packDirty();
        assertEquals(1, dirty.size());
        assertEquals(5.0F, dirty.getFirst().value());
        assertFalse(this.data.getItem(LivingEntity.DATA_HEALTH_ID).isSetToDefault());
    }

    @Test
    void 每隻生物各記各的() throws Exception {
        final Silverfish other = create();
        other.getEntityData().set(LivingEntity.DATA_HEALTH_ID, 4.0F);
        this.assertHealth(1.0F);
        assertEquals(4.0F, other.getHealth());
    }

    @Test
    void 外掛替同一隻生物另外做一份時不影響真正的生命值() throws Exception {
        this.data.set(LivingEntity.DATA_HEALTH_ID, 9.0F);
        final SynchedEntityData copy = build(this.mob);
        this.assertHealth(9.0F);
        copy.set(LivingEntity.DATA_HEALTH_ID, 0.0F);
        this.assertHealth(9.0F);
        this.data.set(LivingEntity.DATA_HEALTH_ID, 8.0F);
        this.assertHealth(8.0F);
    }

    /** 同步資料在 Entity 的建構子裡就建立，之後才輪到 LivingEntity 的欄位初始值，寫了會把記住的蓋掉。 */
    @Test
    void 生物的建構子不會重設記住的生命值() throws Exception {
        final TreeSet<String> writers = new TreeSet<>();
        try (InputStream in = LivingEntity.class.getResourceAsStream("/" + LivingEntity.class.getName().replace('.', '/') + ".class")) {
            new ClassReader(in).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(final int access, final String method, final String descriptor, final String signature, final String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitFieldInsn(final int opcode, final String owner, final String name, final String fieldDescriptor) {
                            if (opcode == Opcodes.PUTFIELD && name.equals("lightcone$health")) {
                                writers.add(method);
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG);
        }
        assertEquals("[]", writers.toString());
    }

    /** 記住的那一份只在 setValue 更新，上游多了別的寫入方式時要跟著改。 */
    @Test
    void 同步資料的值只在建立時和setValue裡寫入() throws Exception {
        final TreeSet<String> writers = new TreeSet<>();
        for (final Class<?> type : List.of(SynchedEntityData.class, SynchedEntityData.DataItem.class, SynchedEntityData.Builder.class, HealthItem.class)) {
            try (InputStream in = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
                new ClassReader(in).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public MethodVisitor visitMethod(final int access, final String method, final String descriptor, final String signature, final String[] exceptions) {
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override
                            public void visitFieldInsn(final int opcode, final String owner, final String name, final String fieldDescriptor) {
                                if (opcode == Opcodes.PUTFIELD && owner.endsWith("SynchedEntityData$DataItem") && name.equals("value")) {
                                    writers.add(type.getSimpleName() + "." + method);
                                }
                            }
                        };
                    }
                }, ClassReader.SKIP_DEBUG);
            }
        }
        assertEquals("[DataItem.<init>, DataItem.setValue]", writers.toString());
    }
}
