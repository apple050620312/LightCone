package lightcone.entity;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerMobCapsTest {

    private static final int LIMIT = 70;
    private static Unsafe unsafe;
    private static ChunkMap map;

    /** 只有位置、模式與數量的玩家。 */
    private static final class Player extends ServerPlayer {
        private Vec3 at;
        private boolean spectator;
        private int simulation;

        private Player() {
            super(null, null, null, null);
        }

        static Player of(final double x, final double z, final int simulation, final boolean spectator) throws ReflectiveOperationException {
            final Player player = (Player)unsafe.allocateInstance(Player.class);
            player.at = new Vec3(x, 64.0, z);
            player.simulation = simulation;
            player.spectator = spectator;
            for (final String name : List.of("mobCounts", "mobBackoffCounts")) {
                final Field field = ServerPlayer.class.getField(name);
                unsafe.putObject(player, unsafe.objectFieldOffset(field), new int[MobCategory.values().length]);
            }
            return player;
        }

        /** 玩家所在區塊周圍的正方形，和伺服器登記附近玩家的方式相同。 */
        boolean within(final ChunkPos pos, final int distance) {
            return Math.max(Math.abs(pos.x() - ((int)Math.floor(this.at.x) >> 4)), Math.abs(pos.z() - ((int)Math.floor(this.at.z) >> 4))) <= distance;
        }

        @Override
        public Vec3 position() {
            return this.at;
        }

        @Override
        public boolean isSpectator() {
            return this.spectator;
        }
    }

    @BeforeAll
    static void setUp() throws ReflectiveOperationException {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        unsafe = (Unsafe)field.get(null);
        map = (ChunkMap)unsafe.allocateInstance(ChunkMap.class);
    }

    private static ReferenceList<ServerPlayer> near(final List<Player> players, final ChunkPos pos, final boolean ticking) {
        final ReferenceList<ServerPlayer> list = new ReferenceList<>(new ServerPlayer[0]);
        for (final Player player : players) {
            if (player.within(pos, ticking ? player.simulation : 8)) {
                list.add(player);
            }
        }
        return list;
    }

    private static void spawn(final List<Player> players, final ChunkPos pos, final int count) {
        for (int i = 0; i < count; ++i) {
            PlayerMobCaps.count(map, near(players, pos, false), pos, MobCategory.MONSTER);
        }
    }

    private static int left(final List<Player> players, final ChunkPos pos) {
        return PlayerMobCaps.left(map, near(players, pos, true), near(players, pos, false), pos, MobCategory.MONSTER, LIMIT);
    }

    @Test
    void 模擬距離外的生物也算進上限() throws ReflectiveOperationException {
        final List<Player> players = List.of(Player.of(8.0, 8.0, 4, false));
        spawn(players, new ChunkPos(7, 0), 30);
        assertEquals(LIMIT - 30, left(players, new ChunkPos(2, 0)));
        spawn(players, new ChunkPos(8, 0), 30); // 中心剛好 128 格，和原版一樣不算
        assertEquals(LIMIT - 30, left(players, new ChunkPos(2, 0)));
    }

    @Test
    void 只有旁觀者讓區塊運作時看附近的玩家() throws ReflectiveOperationException {
        final List<Player> players = List.of(Player.of(8.0, 8.0, 4, false), Player.of(120.0, 8.0, 4, true));
        final ChunkPos pos = new ChunkPos(6, 0);
        assertEquals(LIMIT, left(players, pos));
        spawn(players, pos, LIMIT);
        assertEquals(0, left(players, pos));
    }

    @Test
    void 讓區塊運作的玩家在一百二十八格外時看附近的玩家() throws ReflectiveOperationException {
        final List<Player> players = List.of(Player.of(0.5, 0.5, 6, false), Player.of(216.0, 104.0, 6, false));
        final ChunkPos pos = new ChunkPos(6, 6);
        spawn(players, pos, LIMIT);
        assertEquals(0, left(players, pos));
    }

    @Test
    void 沒有玩家讓區塊運作時照舊() throws ReflectiveOperationException {
        assertEquals(Integer.MAX_VALUE, left(List.of(Player.of(8.0, 8.0, 4, false)), new ChunkPos(6, 0)));
        assertEquals(Integer.MAX_VALUE, PlayerMobCaps.left(map, null, null, new ChunkPos(0, 0), MobCategory.MONSTER, LIMIT));
    }

    /** 不管玩家在哪裡、是什麼模式，能生成的區塊生到上限之後就不可以再生。 */
    @Test
    void 能生成的區塊都有上限() throws ReflectiveOperationException {
        final Random random = new Random(42L);
        int spawnable = 0;
        for (int round = 0; round < 20_000; ++round) {
            final int simulation = 2 + random.nextInt(11);
            final List<Player> players = new ArrayList<>();
            for (int i = 1 + random.nextInt(4); i > 0; --i) {
                players.add(Player.of(random.nextDouble() * 400.0, random.nextDouble() * 400.0, simulation, random.nextInt(3) == 0));
            }
            final ChunkPos pos = new ChunkPos(random.nextInt(25), random.nextInt(25));
            if (left(players, pos) == Integer.MAX_VALUE || players.stream().noneMatch(player -> map.playerIsCloseEnoughForSpawning(player, pos, 16384.0))) {
                continue; // 沒有人讓它運作，或 128 格內沒有玩家，原本就不生成
            }
            ++spawnable;
            spawn(players, pos, LIMIT);
            assertTrue(left(players, pos) <= 0, "第 " + round + " 組還能一直生成");
        }
        assertTrue(spawnable > 5_000, "測到的太少：" + spawnable);
    }
}
