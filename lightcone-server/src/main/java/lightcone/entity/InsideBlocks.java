package lightcone.entity;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import java.lang.reflect.Method;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * 實體這次移動經過的方塊會不會對它做任何事。
 *
 * <p>火、壓力板、傳送門與液體會影響碰到的實體，其他多數方塊不會。經過的範圍裡全部都不會影響實體時，逐格檢查一定什麼都不會發生，
 * 可以整段省下。只要有一格可能有影響、不屬於目前的區域或還沒有載入，就照原本的方式檢查。
 */
public final class InsideBlocks {

    /** 範圍往外多取的距離。原本的檢查會把交點往方塊裡推，最多約 1.5E-5，多取這些就一定包含它看的每一格。 */
    private static final double MARGIN = 2.0E-5;
    /** 最多看這麼多格。移動得很遠時範圍太大，沿路檢查比較快。 */
    private static final long LIMIT = 64;
    /**
     * 超過這個座標時照原本的方式檢查。原本的檢查用 float 計算方塊邊界，座標超過 2 的 24 次方時會差到一格，
     * 看到的方塊不一定在範圍裡。
     */
    static final double FARTHEST = 1.6E7;

    private static final byte HARMLESS = 1;
    private static final byte AFFECTS = 2;

    private static final ClassValue<Boolean> BLOCKS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            return overrides(type, BlockBehaviour.class, "entityInside", false);
        }
    };
    private static final ClassValue<Boolean> STATES = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            return overrides(type, BlockBehaviour.BlockStateBase.class, "entityInside", false);
        }
    };
    private static final ClassValue<Boolean> ENTITIES = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            return !overrides(type, Entity.class, "onInsideBlock", false) && !overrides(type, Entity.class, "makeBoundingBox", true);
        }
    };

    private InsideBlocks() {}

    /** 這種方塊有自己的處理，碰到它的實體可能會受影響。液體另外看方塊裡的內容。 */
    static boolean affects(final Class<?> block) {
        return BLOCKS.get(block);
    }

    /** 這個方塊和裡面的液體都不會影響碰到的實體。 */
    static boolean harmless(final BlockState state) {
        byte known = state.lightcone$inside;
        if (known == 0) {
            // 有的外掛會產生自己的方塊狀態類別，也要看它有沒有自己的處理
            state.lightcone$inside = known = affects(state.getBlock().getClass()) || STATES.get(state.getClass()) ? AFFECTS : HARMLESS;
        }
        return known == HARMLESS && state.getFluidState().isEmpty();
    }

    /**
     * 這種實體可以省下檢查。玩家碰到任何方塊都要記錄進度，不可以省；
     * 外掛自己寫的實體改過碰撞盒的算法時，也照原本的方式檢查。
     */
    public static boolean skips(final Class<?> entity) {
        return ENTITIES.get(entity);
    }

    /** 從這個類別往上找到 {@code base} 為止，有沒有哪一層自己寫了這個方法。讀不到時當成有。 */
    private static boolean overrides(final Class<?> type, final Class<?> base, final String name, final boolean onlyPlugins) {
        try {
            for (Class<?> at = type; at != null && at != base; at = at.getSuperclass()) {
                if (onlyPlugins && at.getName().startsWith("net.minecraft.")) {
                    continue;
                }
                for (final Method method : at.getDeclaredMethods()) {
                    if (method.getName().equals(name)) {
                        return true;
                    }
                }
            }
            return false;
        } catch (final LinkageError | RuntimeException ex) {
            return true;
        }
    }

    /** 碰撞盒在這次移動裡掃過的範圍。 */
    public static final class Reach {

        private double minX = Double.POSITIVE_INFINITY;
        private double minY = Double.POSITIVE_INFINITY;
        private double minZ = Double.POSITIVE_INFINITY;
        private double maxX = Double.NEGATIVE_INFINITY;
        private double maxY = Double.NEGATIVE_INFINITY;
        private double maxZ = Double.NEGATIVE_INFINITY;

        /** 加上一段移動。依軸分段走時，中間每一段的碰撞盒也都在起點與終點圍成的範圍裡。 */
        public void add(final AABB boxAtTarget, final Vec3 from, final Vec3 to) {
            final double backX = from.x - to.x;
            final double backY = from.y - to.y;
            final double backZ = from.z - to.z;
            this.minX = Math.min(this.minX, boxAtTarget.minX + Math.min(backX, 0.0));
            this.minY = Math.min(this.minY, boxAtTarget.minY + Math.min(backY, 0.0));
            this.minZ = Math.min(this.minZ, boxAtTarget.minZ + Math.min(backZ, 0.0));
            this.maxX = Math.max(this.maxX, boxAtTarget.maxX + Math.max(backX, 0.0));
            this.maxY = Math.max(this.maxY, boxAtTarget.maxY + Math.max(backY, 0.0));
            this.maxZ = Math.max(this.maxZ, boxAtTarget.maxZ + Math.max(backZ, 0.0));
        }

        /** 這一格在範圍裡。 */
        boolean contains(final int x, final int y, final int z) {
            return x >= first(this.minX) && x <= last(this.maxX)
                && y >= first(this.minY) && y <= last(this.maxY)
                && z >= first(this.minZ) && z <= last(this.maxZ);
        }

        /** 範圍裡的方塊都屬於目前的區域、都已經載入，而且全部不會影響實體。 */
        public boolean harmless(final ServerLevel level) {
            // 也排除還沒有加上任何移動，或座標不是數字的情況
            if (!(this.minX > -FARTHEST && this.minX <= this.maxX && this.maxX < FARTHEST
                && this.minY > -FARTHEST && this.minY <= this.maxY && this.maxY < FARTHEST
                && this.minZ > -FARTHEST && this.minZ <= this.maxZ && this.maxZ < FARTHEST)) {
                return false;
            }
            final int fromX = first(this.minX);
            final int fromY = first(this.minY);
            final int fromZ = first(this.minZ);
            final int toX = last(this.maxX);
            final int toY = last(this.maxY);
            final int toZ = last(this.maxZ);
            if ((toX - fromX + 1L) * (toY - fromY + 1L) * (toZ - fromZ + 1L) > LIMIT) {
                return false;
            }
            if (!TickThread.isTickThreadFor(level, fromX >> 4, fromZ >> 4, toX >> 4, toZ >> 4)) {
                return false;
            }
            final RegionizedWorldData data = level.getCurrentWorldData();
            if (data == null || data.captureTreeGeneration) { // 關閉伺服器時沒有目前的區域
                return false;
            }
            for (int chunkZ = fromZ >> 4; chunkZ <= toZ >> 4; chunkZ++) {
                for (int chunkX = fromX >> 4; chunkX <= toX >> 4; chunkX++) {
                    final LevelChunk chunk = level.getChunkSource().getChunkAtIfLoadedImmediately(chunkX, chunkZ);
                    if (chunk == null) {
                        return false;
                    }
                    final int endX = Math.min(toX, (chunkX << 4) + 15);
                    final int endZ = Math.min(toZ, (chunkZ << 4) + 15);
                    for (int y = fromY; y <= toY; y++) {
                        for (int z = Math.max(fromZ, chunkZ << 4); z <= endZ; z++) {
                            for (int x = Math.max(fromX, chunkX << 4); x <= endX; x++) {
                                if (!InsideBlocks.harmless(chunk.getBlockStateFinal(x, y, z))) {
                                    return false;
                                }
                            }
                        }
                    }
                }
            }
            return true;
        }

        private static int first(final double min) {
            return Mth.floor(min - MARGIN);
        }

        private static int last(final double max) {
            return Mth.floor(max + MARGIN);
        }
    }
}
