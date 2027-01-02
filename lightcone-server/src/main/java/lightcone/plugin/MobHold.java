package lightcone.plugin;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.plugin.configuration.PluginMeta;
import lightcone.entity.GoalList;
import lightcone.world.WorldUnloadedException;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Animal;
import org.bukkit.event.entity.EntityDismountEvent;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.entity.EntityUnleashEvent;
import org.bukkit.event.vehicle.VehicleExitEvent;
import org.jspecify.annotations.Nullable;

/**
 * 生物自己的動作開始之前先取得外掛權杖，保留到牠的 tick 結束。
 *
 * <p>行為、藥水效果都是一項接一項處理，每一項都可能執行外掛的程式碼。做到一半才等待的話，別的外掛會在中間改掉同一份清單，
 * 或把牠搬到別的區域，剩下的部分就不能再做了。
 */
public final class MobHold {

    private static final ActionHold.Events EFFECT_EVENTS = ActionHold.events(EntityPotionEffectEvent.getHandlerList());
    private static final ActionHold.Events REMOVAL_EVENTS = ActionHold.events(
        EntityRemoveEvent.getHandlerList(), EntityPotionEffectEvent.getHandlerList(), EntityDismountEvent.getHandlerList(),
        VehicleExitEvent.getHandlerList(), EntityUnleashEvent.getHandlerList()
    );

    private MobHold() {}

    /**
     * 執行行為之前呼叫。排隊的外掛的行為一律先取得；標示支援的外掛只有試過存取別的區域的那一種才取得。
     *
     * @param runningOnly 這個 tick 只更新正在執行的行為
     * @return 等待期間牠不在了，或換到別的區域，這個 tick 不可以再處理
     */
    public static boolean lostBeforeGoals(final Mob mob, final boolean runningOnly) {
        final PluginMeta queued = PluginTiers.hasQueued() ? queued(mob, runningOnly) : null;
        if (queued != null) {
            return ActionHold.beforeAction(queued.getName()) && isLost(mob);
        }
        if (!NativeAccess.mobsBorrow()) {
            return false;
        }
        final NativeAccess.GoalKind borrower = borrower(mob, runningOnly);
        if (borrower == null || !NativeAccess.beforeGoals(borrower)) {
            return false;
        }
        WorldUnloadedException.check();
        return isLost(mob);
    }

    /** 牠的行為屬於哪個排隊的外掛。 */
    private static @Nullable PluginMeta queued(final Mob mob, final boolean runningOnly) {
        PluginMeta plugin = mob.getBrain().lightcone$plugin();
        if (plugin == null) {
            plugin = GoalList.plugin(mob.getGoalSelector().getAvailableGoals(), runningOnly);
        }
        if (plugin == null) {
            plugin = GoalList.plugin(mob.targetSelector.getAvailableGoals(), runningOnly);
        }
        return plugin;
    }

    /** 牠有沒有存取過別的區域的那一種行為。同一個外掛的其他行為不算。 */
    private static NativeAccess.@Nullable GoalKind borrower(final Mob mob, final boolean runningOnly) {
        NativeAccess.GoalKind kind = NativeAccess.borrower(mob.getBrain().lightcone$natives());
        if (kind == null) {
            kind = GoalList.borrower(mob.getGoalSelector().getAvailableGoals(), runningOnly);
        }
        if (kind == null) {
            kind = GoalList.borrower(mob.targetSelector.getAvailableGoals(), runningOnly);
        }
        return kind;
    }

    /** 讀取或改變藥水效果之前呼叫。@return 等待期間牠不在了，或換到別的區域，不可以再改牠的效果 */
    public static boolean lostBeforeEffects(final LivingEntity entity) {
        return ActionHold.beforeAction(EFFECT_EVENTS) && isLost(entity);
    }

    /** 從世界移除之前呼叫。@return 等待過，要重新判斷還要不要移除 */
    public static boolean waitedBeforeRemoval(final LivingEntity entity) {
        // 移除時效果可能生出生物、放置方塊或爆炸，事件列不完
        return ActionHold.beforeAction(entity.getActiveEffects().isEmpty() ? REMOVAL_EVENTS : ActionHold.ANY);
    }

    /** 兩隻動物要生出後代之前呼叫。@return 等待期間有一隻不在了，或不再想繁殖，這次不可以生 */
    public static boolean lostBeforeBreeding(final Animal animal, final Animal partner) {
        // 後代、經驗、進度與統計都會通知外掛，事件列不完
        final boolean animalInLove = animal.isInLove();
        final boolean partnerInLove = partner.isInLove();
        return ActionHold.beforeAction(ActionHold.ANY)
            && (isLost(animal) || isLost(partner) || animalInLove && !animal.isInLove() || partnerInLove && !partner.isInLove());
    }

    /** 生物自己掉出物品之前呼叫，例如下蛋。@return 等待期間牠不在了，或換到別的區域，不可以再掉 */
    public static boolean lostBeforeGift(final LivingEntity entity) {
        return ActionHold.beforeAction(ActionHold.ANY) && isLost(entity);
    }

    /** 等待之後呼叫：牠不在了，或換到別的區域。 */
    public static boolean isLost(final Entity entity) {
        return entity.isRemoved() || !TickThread.isTickThreadFor(entity);
    }
}
