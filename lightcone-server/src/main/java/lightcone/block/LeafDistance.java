package lightcone.block;

import lightcone.compat.OwnMethods;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * 樹葉重新計算自己和原木的距離。有一片樹葉改變時，周圍的樹葉都會排程再算一次，但多數算出來和原本相同，什麼都不會改變。
 *
 * <p>有排隊的外掛監聽方塊事件時，每次更新之前都要先等到外掛權杖。先看出這次什麼都不會改變，就不必為它等待。
 */
public final class LeafDistance {

    private static final Direction[] DIRECTIONS = Direction.values();

    /** 更新的方式被換過的樹葉與方塊狀態，不知道它會做什麼。 */
    private static final ClassValue<Boolean> OTHER_LEAVES = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            return OwnMethods.has(type, LeavesBlock.class, "tick");
        }
    };
    private static final ClassValue<Boolean> OTHER_STATES = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            return OwnMethods.has(type, BlockBehaviour.BlockStateBase.class, "tick");
        }
    };

    private LeafDistance() {}

    /**
     * 現在更新這個位置的樹葉，不會改變任何東西。
     *
     * @return {@code false} 也包括看不出來的情況，要照原本的方式更新
     */
    public static boolean isSettled(final ServerLevel level, final BlockPos pos, final LeavesBlock leaves) {
        if (OTHER_LEAVES.get(leaves.getClass())) {
            return false;
        }
        final int chunkX = pos.getX() >> 4;
        final int chunkZ = pos.getZ() >> 4;
        final LevelChunk chunk = level.getChunkIfLoaded(chunkX, chunkZ);
        if (chunk == null) {
            return false;
        }
        final BlockState state = chunk.getBlockState(pos);
        if (!state.is(leaves) || !state.hasProperty(LeavesBlock.DISTANCE) || OTHER_STATES.get(state.getClass())) {
            return false;
        }
        int distance = LeavesBlock.DECAY_DISTANCE;
        final BlockPos.MutableBlockPos next = new BlockPos.MutableBlockPos();
        for (final Direction direction : DIRECTIONS) {
            next.setWithOffset(pos, direction);
            final int nextX = next.getX() >> 4;
            final int nextZ = next.getZ() >> 4;
            final LevelChunk at = nextX == chunkX && nextZ == chunkZ ? chunk : level.getChunkIfLoaded(nextX, nextZ);
            if (at == null) {
                return false; // 原本的更新會先載入它
            }
            distance = Math.min(distance, LeavesBlock.getOptionalDistanceAt(at.getBlockState(next)).orElse(LeavesBlock.DECAY_DISTANCE) + 1);
            if (distance == 1) {
                break;
            }
        }
        return state.getValue(LeavesBlock.DISTANCE) == distance;
    }
}
