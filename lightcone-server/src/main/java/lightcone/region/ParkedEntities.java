package lightcone.region;

import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.EntityLookup;
import com.mojang.logging.LogUtils;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.raid.Raider;
import org.bukkit.inventory.InventoryHolder;
import org.slf4j.Logger;

/**
 * 停放的區塊裡的實體。它們本來就不執行，停放時只是離開區域的清單；仍然查得到，也沒有觸發離開世界的事件。
 *
 * <p>位置的主人要使用其中任何一個時，整個區塊先回到區域，所以拿到的人不會察覺差別。
 */
public final class ParkedEntities {

    private static final Logger LOGGER = LogUtils.getLogger();

    private ParkedEntities() {}

    /**
     * 目前的執行緒擁有實體所在的區塊時，讓那個區塊回到區域。回傳實體現在屬於目前的區域。
     *
     * <p>以登記的區塊為準：正在移動的實體，座標會先變成新的位置。
     */
    public static boolean wakeIfOwned(final Entity entity) {
        if (entity.lightcone$parked && entity.level() instanceof final ServerLevel world) {
            IdleChunks.wakeIfOwned(world, entity.moonrise$getSectionX(), entity.moonrise$getSectionZ());
        }
        return !entity.lightcone$parked;
    }

    /** 玩家會看到的、和別的實體有關聯的、或區域還在使用的實體，會讓整個區塊不能停放。 */
    static boolean canPark(final ServerLevel world, final ChunkEntitySlices slices) {
        if (slices.isEmpty()) {
            return true;
        }
        final java.util.List<Entity> entities = slices.getAllEntities();
        for (final Entity entity : entities) {
            if (!canPark(world, entity)) {
                return false;
            }
        }
        final int reach = trackReach(entities);
        final ChunkMap chunkMap = world.getChunkSource().chunkMap;
        for (final ServerPlayer player : world.getLocalPlayers()) {
            final int distance = Math.max(Math.abs(player.chunkPosition().x() - slices.chunkX), Math.abs(player.chunkPosition().z() - slices.chunkZ));
            if (distance <= Math.min(reach, chunkMap.lightcone$viewDistance(player))) {
                return false;
            }
        }
        return true;
    }

    private static boolean canPark(final ServerLevel world, final Entity entity) {
        if (entity instanceof Player || entity instanceof EnderDragon || entity.isAlwaysTicking() || entity.isRemoved() || entity.handoff != null
            || entity.isPassenger() || entity.isVehicle() || entity instanceof final Leashable leashable && leashable.isLeashed()
            || entity instanceof final Raider raider && raider.hasActiveRaid()
            || entity instanceof final AbstractVillager villager && villager.isTrading()
            || entity instanceof final LivingEntity living && living.isTransmittingWaypoint()
            || entity.getBukkitEntity().taskScheduler.lightcone$hasTasks()) {
            return false;
        }
        final ChunkMap.TrackedEntity tracker = entity.moonrise$getTrackedEntity();
        if (tracker != null && !tracker.seenBy.isEmpty()) {
            return false;
        }
        if (entity.getBukkitEntity() instanceof final InventoryHolder holder && !holder.getInventory().getViewers().isEmpty()) {
            return false;
        }
        // 生怪的上限由整個區域一起計算時，不可以離開區域的清單。每位玩家各自計算的，由 PlayerMobCaps.countParked 加回去
        final MobCategory category = entity.getType().getCategory();
        return category == MobCategory.MISC || world.paperConfig().entities.spawning.perPlayerMobSpawns
            && world.environmentAttributes().getValue(EnvironmentAttributes.NATURAL_MOB_SPAWNS, entity.blockPosition()).getMobSpawnCost(entity.getType()) == null;
    }

    /** 玩家在幾個區塊以內會看到裡面的實體。 */
    static int trackReach(final Iterable<Entity> entities) {
        int range = 0;
        for (final Entity entity : entities) {
            final ChunkMap.TrackedEntity tracker = entity.moonrise$getTrackedEntity();
            if (tracker != null) {
                range = Math.max(range, tracker.lightcone$range());
            }
        }
        return range + 15 >> 4;
    }

    /** @return 停放的瞬間有外掛排了工作，必須再請區域喚醒 */
    static boolean park(final RegionizedWorldData worldData, final ChunkEntitySlices slices, final FreezeGate gate) {
        boolean scheduled = false;
        for (final Entity entity : slices.getAllEntities()) {
            entity.lightcone$parked = true;
            if (entity instanceof final Mob mob) {
                worldData.removeNavigatingMob(mob);
            }
            worldData.removeLoadedEntity(entity);
            worldData.trackerEntities.remove(entity);
            worldData.removeEntity(entity);
            scheduled |= entity.getBukkitEntity().taskScheduler.lightcone$park();
        }
        slices.lightcone$parked = slices.isEmpty() ? null : gate;
        return scheduled;
    }

    static void unpark(final RegionizedWorldData worldData, final ChunkEntitySlices slices, final long tickOffset, final long redstoneOffset) {
        slices.lightcone$parked = null;
        for (final Entity entity : slices.getAllEntities()) {
            // 不管之後發生什麼事，每個實體都要先回到區域。留在外面的話，區域處理這個區塊時會失敗，伺服器就會停止
            worldData.lightcone$restoreEntity(entity);
            entity.lightcone$parked = false;
            try {
                unpark(worldData, entity, tickOffset, redstoneOffset);
            } catch (final Exception ex) {
                LOGGER.error("停放的實體 {}（{}，區塊 {},{}）沒有完全恢復，已略過", entity.getType(), entity.getUUID(), slices.chunkX, slices.chunkZ, ex);
            }
        }
    }

    private static void unpark(final RegionizedWorldData worldData, final Entity entity, final long tickOffset, final long redstoneOffset) {
        if (EntityLookup.getEntityStatus(entity).isAccessible()) {
            worldData.addLoadedEntity(entity);
            if (entity instanceof final Mob mob) {
                worldData.addNavigatingMob(mob);
            }
            if (entity.moonrise$getTrackedEntity() != null) {
                worldData.trackerEntities.add(entity);
            }
        }
        entity.getBukkitEntity().taskScheduler.lightcone$unpark(worldData.entitySchedulerTickList);
        entity.updateTicks(tickOffset, redstoneOffset);
    }
}
