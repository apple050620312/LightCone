package lightcone.entity;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import java.util.List;
import lightcone.region.IdleChunks;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason;
import org.jspecify.annotations.Nullable;

/**
 * 每位玩家的生怪上限計入 128 格內的生物，和原版的範圍相同。
 *
 * <p>模擬距離小於 8 時，相鄰的玩家會共用名額。{@code ServerChunkCache} 因此每個 tick 打亂區塊的先後，否則排在前面的區塊會一直先用掉名額，
 * 另一位玩家附近的生物會越來越少。
 *
 * <p>計數（{@link #count}、{@link #fail}）和算名額（{@link #left}）看的必須是同一群玩家：算名額時看了沒有計數的人，他的名額永遠用不完，
 * 那個區塊就會一直生成。
 *
 * <p>從 CanvasMC 換過來的伺服器（{@code mobCapCanvasRange}）不走這裡，計數與名額都在原本的位置，只有 {@link #countParked(ServerLevel)} 共用。
 */
public final class PlayerMobCaps {

    private static final double RANGE_SQUARED = 128.0D * 128.0D;
    private static final int RANGE_CHUNKS = 128 >> 4;

    private PlayerMobCaps() {}

    /** 有一隻生物，附近每位玩家的數量都加一。 */
    public static void count(final ServerLevel level, final Entity entity) {
        final ChunkPos pos = entity.chunkPosition();
        count(level.getChunkSource().chunkMap, level.moonrise$getNearbyPlayers().getPlayers(pos, NearbyPlayers.NearbyMapType.SPAWN_RANGE), pos, entity.getType().getCategory());
    }

    static void count(final ChunkMap map, final @Nullable ReferenceList<ServerPlayer> near, final ChunkPos pos, final MobCategory category) {
        if (near == null) {
            return;
        }
        final ServerPlayer[] players = near.getRawDataUnchecked();
        for (int i = 0, len = near.size(); i < len; ++i) {
            if (counts(map, players[i], pos)) {
                ++players[i].mobCounts[category.ordinal()];
            }
        }
    }

    /** 停放中的區塊離開了區域的清單，計數時走訪不到裡面的生物。把範圍內的加回去，停放前後的數量才會一樣。 */
    public static void countParked(final ServerLevel level) {
        final boolean square = level.lightcone$settings.mobCapCanvasRange;
        if (!IdleChunks.ENABLED || !square && !level.lightcone$settings.mobCapFullRange) {
            return; // 關閉時只算會執行的範圍，停放的區塊都在範圍外
        }
        final ChunkMap map = level.getChunkSource().chunkMap;
        for (final ServerPlayer player : level.getLocalPlayers()) {
            countParked(map, player, square, (chunkX, chunkZ) -> IdleChunks.countedMobs(level, chunkX, chunkZ));
        }
    }

    /** 這個位置停放中的區塊裡，計入上限的生物依種類各有幾隻；沒有停放或沒有生物時是 null。 */
    interface ParkedMobs {
        int @Nullable [] at(int chunkX, int chunkZ);
    }

    /** @param square 計入 8 個區塊內的全部，旁觀者也算；否則和原版相同 */
    static void countParked(final ChunkMap map, final ServerPlayer player, final boolean square, final ParkedMobs parked) {
        final Vec3 at = player.position();
        final int centerX = Mth.floor(at.x) >> 4;
        final int centerZ = Mth.floor(at.z) >> 4;
        for (int chunkZ = centerZ - RANGE_CHUNKS; chunkZ <= centerZ + RANGE_CHUNKS; ++chunkZ) {
            for (int chunkX = centerX - RANGE_CHUNKS; chunkX <= centerX + RANGE_CHUNKS; ++chunkX) {
                final int[] mobs = parked.at(chunkX, chunkZ);
                if (mobs != null && (square || counts(map, player, new ChunkPos(chunkX, chunkZ)))) {
                    for (int i = 0; i < mobs.length; ++i) {
                        player.mobCounts[i] += mobs[i];
                    }
                }
            }
        }
    }

    /** 依種類計算這些實體有幾隻計入上限，條件和 {@code NaturalSpawner.createState} 相同。一隻都沒有時是 null。 */
    public static int @Nullable [] countedMobs(final ServerLevel level, final List<Entity> entities) {
        final boolean all = level.paperConfig().entities.spawning.countAllMobsForSpawning;
        int[] counts = null;
        for (final Entity entity : entities) {
            final MobCategory category = entity.getType().getCategory();
            if (category == MobCategory.MISC || entity instanceof final Mob mob && (mob.isPersistenceRequired() || mob.requiresCustomPersistence())
                || !all && entity.spawnReason != SpawnReason.NATURAL && entity.spawnReason != SpawnReason.CHUNK_GEN) {
                continue;
            }
            if (counts == null) {
                counts = new int[MobCategory.values().length];
            }
            ++counts[category.ordinal()];
        }
        return counts;
    }

    /**
     * 這個區塊還能生幾隻：看讓它運作的玩家，取剩下名額最少的。
     *
     * @return 沒有玩家讓它運作時是 {@link Integer#MAX_VALUE}
     */
    public static int left(final ServerLevel level, final ChunkPos pos, final MobCategory category, final int limit) {
        final NearbyPlayers nearby = level.moonrise$getNearbyPlayers();
        return left(level.getChunkSource().chunkMap, nearby.getPlayers(pos, NearbyPlayers.NearbyMapType.TICK_VIEW_DISTANCE), nearby.getPlayers(pos, NearbyPlayers.NearbyMapType.SPAWN_RANGE), pos, category, limit);
    }

    static int left(final ChunkMap map, final @Nullable ReferenceList<ServerPlayer> ticking, final @Nullable ReferenceList<ServerPlayer> near, final ChunkPos pos, final MobCategory category, final int limit) {
        if (ticking == null || ticking.size() == 0) {
            return Integer.MAX_VALUE;
        }
        final int left = left(map, ticking, pos, category, limit);
        // 讓它運作的只有旁觀者，或都在 128 格外（模擬距離 6、7 的角落）時，看 128 格內的其他玩家
        return left != Integer.MAX_VALUE || near == null ? left : left(map, near, pos, category, limit);
    }

    private static int left(final ChunkMap map, final ReferenceList<ServerPlayer> list, final ChunkPos pos, final MobCategory category, final int limit) {
        final ServerPlayer[] players = list.getRawDataUnchecked();
        int left = Integer.MAX_VALUE;
        for (int i = 0, len = list.size(); i < len; ++i) {
            if (counts(map, players[i], pos)) {
                left = Math.min(left, limit - map.getMobCountNear(players[i], category));
            }
        }
        return left;
    }

    /**
     * 這個位置的生成被外掛取消了：會暫時減少名額，失敗越多次越少嘗試。
     * 和 {@link #left} 看同一群玩家，否則名額不會變少，外掛每個 tick 都會收到事件。
     */
    public static void fail(final ServerLevel level, final ChunkPos pos, final MobCategory category) {
        final NearbyPlayers nearby = level.moonrise$getNearbyPlayers();
        fail(level.getChunkSource().chunkMap, nearby.getPlayers(pos, NearbyPlayers.NearbyMapType.TICK_VIEW_DISTANCE), nearby.getPlayers(pos, NearbyPlayers.NearbyMapType.SPAWN_RANGE), pos, category);
    }

    static void fail(final ChunkMap map, final @Nullable ReferenceList<ServerPlayer> ticking, final @Nullable ReferenceList<ServerPlayer> near, final ChunkPos pos, final MobCategory category) {
        if (ticking != null && ticking.size() != 0 && !fail(map, ticking, pos, category) && near != null) {
            fail(map, near, pos, category);
        }
    }

    /** @return 裡面有沒有計數的玩家 */
    private static boolean fail(final ChunkMap map, final ReferenceList<ServerPlayer> list, final ChunkPos pos, final MobCategory category) {
        final ServerPlayer[] players = list.getRawDataUnchecked();
        boolean any = false;
        for (int i = 0, len = list.size(); i < len; ++i) {
            if (counts(map, players[i], pos)) {
                ++players[i].mobBackoffCounts[category.ordinal()];
                any = true;
            }
        }
        return any;
    }

    /** 和原版相同：旁觀者不算，距離從區塊中心量。 */
    private static boolean counts(final ChunkMap map, final ServerPlayer player, final ChunkPos pos) {
        return map.playerIsCloseEnoughForSpawning(player, pos, RANGE_SQUARED);
    }
}
