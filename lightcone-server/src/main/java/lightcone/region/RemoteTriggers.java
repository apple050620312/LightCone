package lightcone.region;

import ca.spottedleaf.moonrise.common.util.TickThread;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;
import lightcone.world.WorldUnloadedException;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;

/**
 * 玩家離開之後，留在原地的生物才替他完成進度，例如治療村民、繁殖、撿起他丟的物品。
 *
 * <p>進度的條件、獎勵與統計都是玩家的資料，只有玩家自己的區域可以讀寫。所以整個判定透過 {@link PlayerInbox} 交給玩家的 tick，
 * 條件要看的生物交出沒有加入世界的副本。玩家已經登出時不算，和原版找不到他時相同。對象是玩家時不能複製，只判定沒有指定對象的條件。
 */
public final class RemoteTriggers {

    private RemoteTriggers() {}

    /** 目前的執行緒不可以動 {@code player} 的進度。外掛建立的假玩家沒有自己的 tick，交給他不會有人處理，所以照原本的方式當場做。 */
    public static boolean isRemote(final ServerPlayer player) {
        return player.isRealPlayer && !TickThread.isTickThreadFor(player) && !player.lightcone$inbox.isClosing();
    }

    /** 由玩家自己的 tick 執行。 */
    public static void handOver(final ServerPlayer player, final Consumer<ServerPlayer> action) {
        player.lightcone$inbox.offer(action);
    }

    /** 依序交給每位玩家，前一位做完才輪到下一位，所以可以共用同一份副本。 */
    public static void handOverInTurn(final Collection<ServerPlayer> players, final Consumer<ServerPlayer> action) {
        next(List.copyOf(players).iterator(), action);
    }

    private static void next(final Iterator<ServerPlayer> players, final Consumer<ServerPlayer> action) {
        while (players.hasNext()) {
            if (players.next().lightcone$inbox.offer(player -> {
                try {
                    action.accept(player);
                } catch (final WorldUnloadedException ex) {
                    throw ex; // 收件匣會再做一次，到時候才輪到下一位
                } catch (final RuntimeException | Error ex) {
                    next(players, action);
                    throw ex;
                }
                next(players, action);
            })) {
                return;
            }
        }
    }

    /** 玩家屬於目前區域時當場執行，否則交給他。 */
    public static void run(final ServerPlayer player, final Consumer<ServerPlayer> action) {
        if (isRemote(player)) {
            handOver(player, action);
        } else {
            action.accept(player);
        }
    }

    /** 見 {@link RemoteKills#copy}。玩家不能複製，是 null。 */
    @SuppressWarnings("unchecked")
    public static <T extends Entity> T copy(final T entity) {
        return (T)RemoteKills.copy(entity);
    }

    /** 不能複製的略過。 */
    public static List<Entity> copies(final Collection<? extends Entity> entities) {
        final List<Entity> ret = new ArrayList<>(entities.size());
        for (final Entity entity : entities) {
            final Entity copy = RemoteKills.copy(entity);
            if (copy != null) {
                ret.add(copy);
            }
        }
        return ret;
    }

    public static DamageSource copy(final DamageSource source, final ServerPlayer player) {
        return RemoteKills.copy(source, player, source.getEntity() == player);
    }
}
