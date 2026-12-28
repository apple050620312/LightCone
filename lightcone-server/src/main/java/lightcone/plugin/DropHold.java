package lightcone.plugin;

import lightcone.region.BoundaryUpdates;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.Orientation;
import org.bukkit.craftbukkit.event.CraftEventFactory;
import org.jspecify.annotations.Nullable;

/**
 * 「先掉落物品、再移除方塊」的動作使用。掉落時會通知外掛，等待期間別的外掛可能先拿走這個方塊，物品就會多出一份；所以掉落
 * 之前先取得外掛權杖，保留到工作單位結束。
 */
public final class DropHold {

    private static final ActionHold.Events EVENTS = CraftEventFactory.blockEvents(org.bukkit.event.block.BlockExpEvent.getHandlerList());

    private DropHold() {}

    /** 還沒有讀取方塊時使用，等待過也不必重做。 */
    public static void acquire() {
        ActionHold.beforeAction(EVENTS);
    }

    /**
     * 鄰居改變，方塊因此要掉落並移除時，在掉落之前呼叫。
     *
     * @return 等待過，已經用目前的方塊重做這次更新，呼叫的地方直接結束
     */
    public static boolean isRedone(
        final Level level, final BlockPos pos, final Block source, final @Nullable Orientation orientation, final boolean movedByPiston
    ) {
        if (!ActionHold.beforeAction(EVENTS)) {
            return false;
        }
        final BlockState now = BoundaryUpdates.stateFor(level, pos);
        if (now == null) {
            updateLater(level, pos, source, orientation);
        } else {
            now.handleNeighborChanged(level, pos, source, orientation, movedByPiston);
        }
        return true;
    }

    /**
     * 沒有支撐的方塊要掉落並移除之前呼叫。用在和其他方塊一起計算，不能只重做這一格的時候。
     *
     * @return 要掉落的方塊；等待期間被換掉、又有了支撐，或不再屬於目前的區域時是 {@code null}，不可以掉落
     */
    public static @Nullable BlockState recheck(final Level level, final BlockPos pos, final BlockState state) {
        if (!ActionHold.beforeAction(EVENTS)) {
            return state;
        }
        final BlockState now = BoundaryUpdates.stateFor(level, pos);
        if (now == null) {
            updateLater(level, pos, state.getBlock(), null);
            return null;
        }
        return now.is(state.getBlock()) && !now.canSurvive(level, pos) ? now : null;
    }

    /** 這個位置改由別的區域執行，交給它更新。 */
    private static void updateLater(final Level level, final BlockPos pos, final Block source, final @Nullable Orientation orientation) {
        final BlockPos target = pos.immutable();
        BoundaryUpdates.defer(level, target, BoundaryUpdates.UPDATE_REACH, () -> level.neighborChanged(target, source, orientation));
    }
}
