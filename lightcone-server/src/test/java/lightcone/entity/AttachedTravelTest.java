package lightcone.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import lightcone.config.LightConeConfig;
import lightcone.config.TestWorlds;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.BlockAttachedEntity;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import sun.misc.Unsafe;

/** 展示框與畫另外記著附著的方塊。換到別的世界時沒有一起更新的話，會回到原本世界的座標，並連同物品消失。 */
class AttachedTravelTest {

    /** 和拴繩結一樣，由附著的方塊決定座標。 */
    private abstract static class Attached extends BlockAttachedEntity {
        private Attached() {
            super(null, null);
        }
    }

    private static final class Knot extends Attached {
        @Override
        protected void recalculateBoundingBox() {
            this.setPosRaw(this.pos.getX() + 0.5, this.pos.getY() + 0.375, this.pos.getZ() + 0.5);
        }

        @Override
        public boolean survives() {
            return true;
        }

        @Override
        public void dropItem(final ServerLevel level, final Entity causedBy) {}

        @Override
        protected void defineSynchedData(final SynchedEntityData.Builder entityData) {}

        @Override
        public boolean hurtServer(final ServerLevel level, final DamageSource source, final float damage) {
            return false;
        }
    }

    /** 只看座標，碰撞範圍另外由附著的方向決定。 */
    private static final class Box extends Shulker {
        private Box() {
            super(null, null);
        }

        @Override
        protected AABB makeBoundingBox(final Vec3 position) {
            return new AABB(position, position);
        }
    }

    private static Unsafe unsafe;

    @TempDir
    private Path dir;

    @AfterEach
    void defaults() {
        LightConeConfig.load(this.dir.resolve("defaults.yml"));
    }

    @BeforeAll
    static void bootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        unsafe = (Unsafe)field.get(null);
    }

    private static void put(final Object on, final Class<?> type, final String name, final Object value) throws Exception {
        unsafe.putObject(on, unsafe.objectFieldOffset(type.getDeclaredField(name)), value);
    }

    private static <T extends Entity> T entity(final Class<T> kind, final EntityType<?> type, final Vec3 before) throws Exception {
        final T entity = kind.cast(unsafe.allocateInstance(kind));
        put(entity, Entity.class, "level", TestWorlds.world());
        put(entity, Entity.class, "type", type);
        put(entity, Entity.class, "dimensions", type.getDimensions());
        put(entity, Entity.class, "posLock", new Object());
        put(entity, Entity.class, "deltaMovement", Vec3.ZERO);
        put(entity, Entity.class, "position", before);
        put(entity, Entity.class, "blockPosition", BlockPos.containing(before));
        put(entity, Entity.class, "chunkPosition", new ChunkPos(12, 12));
        put(entity, Entity.class, "levelCallback", EntityInLevelCallback.NULL);
        return entity;
    }

    private static void travel(final Entity entity, final Vec3 to) throws Exception {
        final Method transform = Entity.class.getDeclaredMethod("transform", Vec3.class, Float.class, Float.class, Vec3.class);
        transform.setAccessible(true);
        transform.invoke(entity, to, null, null, null);
    }

    @Test
    void shulkerAlignsToTheBlockUnlessTurnedOff() throws Exception {
        LightConeConfig.load(this.dir.resolve("defaults.yml"));
        final Box on = entity(Box.class, EntityTypes.SHULKER, new Vec3(200.5, 64.0, 200.5));
        travel(on, new Vec3(8.2, 100.0, 8.7));
        assertEquals(new Vec3(8.5, 100.0, 8.5), on.position());

        LightConeConfig.load(Files.writeString(this.dir.resolve("off.yml"), "travel:\n  align-shulkers: false\n"));
        final Box off = entity(Box.class, EntityTypes.SHULKER, new Vec3(200.5, 64.0, 200.5));
        travel(off, new Vec3(8.2, 100.0, 8.7));
        assertEquals(new Vec3(8.2, 100.0, 8.7), off.position());
    }

    @Test
    void attachedBlockFollowsTheEntityToTheOtherWorld() throws Exception {
        final Vec3 before = new Vec3(200.5, -57.5, 200.0);
        final Knot entity = entity(Knot.class, EntityTypes.LEASH_KNOT, before);
        put(entity, BlockAttachedEntity.class, "pos", BlockPos.containing(before));
        travel(entity, new Vec3(8.5, 100.2, 8.5));

        assertEquals(new BlockPos(8, 100, 8), entity.getPos());
        assertEquals(new Vec3(8.5, 100.375, 8.5), entity.position());
        assertEquals(entity.position(), new Vec3(entity.xo, entity.yo, entity.zo));
    }
}
