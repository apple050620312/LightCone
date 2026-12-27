package lightcone.entity;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

/**
 * 每位玩家的生怪上限計入 128 格內的生物，和原版的範圍相同。
 *
 * <p>計數（{@link #count}）和算名額（{@link #left}）看的必須是同一群玩家：算名額時看了沒有計數的人，他的名額永遠用不完，
 * 那個區塊就會一直生成。
 */
public final class PlayerMobCaps {

    private static final double RANGE_SQUARED = 128.0D * 128.0D;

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

    /** 和原版相同：旁觀者不算，距離從區塊中心量。 */
    private static boolean counts(final ChunkMap map, final ServerPlayer player, final ChunkPos pos) {
        return map.playerIsCloseEnoughForSpawning(player, pos, RANGE_SQUARED);
    }
}
