package org.bukkit.craftbukkit.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.reflect.Field;
import lightcone.config.TestWorlds;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Location;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

/** 對已經在世界裡的實體呼叫 {@code spawnAt(別的世界)}：只換掉世界的話，原本的區域會在下一個 tick 失敗，整台伺服器停止。 */
class SpawnElsewhereTest {

    private static Unsafe unsafe;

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

    private static void staysInItsWorld(final Class<? extends Entity> type, final Class<? extends CraftEntity> api) throws Exception {
        final ServerLevel home = TestWorlds.world();
        final Entity entity = (Entity)unsafe.allocateInstance(type);
        put(entity, Entity.class, "level", home);
        put(entity, Entity.class, "position", new Vec3(8.0, 64.0, 8.0));
        entity.valid = true;
        final CraftEntity handle = (CraftEntity)unsafe.allocateInstance(api);
        put(handle, CraftEntity.class, "entity", entity);
        final CraftWorld elsewhere = (CraftWorld)unsafe.allocateInstance(CraftWorld.class);
        put(elsewhere, CraftWorld.class, "world", TestWorlds.world());

        assertFalse(handle.spawnAt(new Location(elsewhere, 100.0, 70.0, 100.0), CreatureSpawnEvent.SpawnReason.DEFAULT));
        assertSame(home, entity.level());
        assertEquals(new Vec3(8.0, 64.0, 8.0), entity.position());
    }

    @Test
    void playerStaysInItsWorld() throws Exception {
        staysInItsWorld(ServerPlayer.class, CraftPlayer.class);
    }

    @Test
    void otherEntityStaysInItsWorld() throws Exception {
        staysInItsWorld(ArmorStand.class, CraftArmorStand.class);
    }
}
