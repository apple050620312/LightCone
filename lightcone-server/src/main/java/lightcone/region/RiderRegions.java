package lightcone.region;

import com.mojang.logging.LogUtils;
import io.papermc.paper.threadedregions.ThreadedRegionizer;
import io.papermc.paper.threadedregions.TickRegions;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import java.util.concurrent.TimeUnit;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;

/**
 * 保證互相乘坐的實體一定在同一個區域，其他程式才能直接讀寫自己實體的載具與乘客。
 *
 * <p>傳送與跨區移動都是整組一起處理。會讓兩者分開的只有三個時機：開始乘坐、乘坐後才加入世界，以及區域分割。
 */
public final class RiderRegions {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final RateLimitedLog LOGS = new RateLimitedLog(10L, TimeUnit.SECONDS);

    private RiderRegions() {}

    /** 兩個實體都在世界裡，而且屬於不同區域時不可以乘坐。還沒加入世界的，等加入時由 {@link #detach} 檢查。 */
    public static boolean canRide(final Entity passenger, final Entity vehicle) {
        return !isInWorld(passenger) || isTogether(vehicle, passenger.level(), passenger.moonrise$getSectionX(), passenger.moonrise$getSectionZ());
    }

    /**
     * 登入時還原的載具最後沒有騎上去，可不可以照原版移除。外掛在途中把玩家送走時，載具已經在世界裡，要和裡面的物品一起留下。
     * 玩家正在傳送途中時 {@link #canRide} 一律放行，不能用來判斷。
     */
    public static boolean mayDiscard(final Entity passenger, final Entity vehicle) {
        return !vehicle.isRemoved() && isInWorld(passenger) && canRide(passenger, vehicle);
    }

    /**
     * 加入世界之前呼叫。載具或乘客已經在別的區域時先解除乘坐，實體照常加入；拒絕加入的話，實體會連同裡面的物品一起消失。
     *
     * <p>自己這一邊馬上解除，另一邊由對方的區域在下一個 tick 解除。
     */
    public static void detach(final Entity entity, final Level level, final int chunkX, final int chunkZ) {
        final Entity vehicle = entity.getVehicle();
        if (vehicle != null && !isTogether(vehicle, level, chunkX, chunkZ)) {
            entity.lightcone$forgetVehicle();
            later(vehicle, () -> {
                if (entity.getVehicle() != vehicle) { // 等待期間可能又坐上去了
                    vehicle.lightcone$forgetPassenger(entity);
                }
            });
            report(entity, vehicle);
        }
        for (final Entity passenger : entity.getPassengers()) {
            if (isTogether(passenger, level, chunkX, chunkZ)) {
                continue;
            }
            entity.lightcone$forgetPassenger(passenger);
            later(passenger, () -> {
                if (passenger.getVehicle() == entity && !entity.getPassengers().contains(passenger)) {
                    passenger.lightcone$forgetVehicle();
                }
            });
            report(passenger, entity);
        }
    }

    private static void later(final Entity owner, final Runnable unlink) {
        owner.getBukkitEntity().taskScheduler.schedule((final Entity ignored) -> unlink.run(), null, 1L);
    }

    private static void report(final Entity passenger, final Entity vehicle) {
        final long skipped = LOGS.acquire("join");
        if (skipped >= 0L) {
            LOGGER.warn("乘客與載具在不同的區域，加入世界時已解除乘坐。乘客：{}。載具：{}（同類訊息先前略過 {} 次）",
                SplitFallback.describe(passenger), SplitFallback.describe(vehicle), skipped);
        }
    }

    private static boolean isTogether(final Entity entity, final Level level, final int chunkX, final int chunkZ) {
        if (!isInWorld(entity)) {
            return true;
        }
        if (entity.level() != level) {
            return false;
        }
        final ThreadedRegionizer<TickRegions.TickRegionData, TickRegions.TickRegionSectionData> regions = ((ServerLevel)level).regioniser;
        return regions.getRegionAtUnsynchronised(entity.moonrise$getSectionX(), entity.moonrise$getSectionZ())
            == regions.getRegionAtUnsynchronised(chunkX, chunkZ);
    }

    private static boolean isInWorld(final Entity entity) {
        return !entity.hasNullCallback() && !entity.isRemoved();
    }

    /**
     * 載具與乘客會分到不同區域時，先解除乘坐關係，乘客留在原地。必須在分配實體之前呼叫。
     *
     * <p>兩者相距這麼遠，只會發生在外掛讓遠處的實體乘坐、位置還沒更新的那個 tick。這時持有分組器的鎖，
     * 原區域也已經失效，所以不觸發下車事件。
     */
    public static <T> void separate(final Long2ReferenceOpenHashMap<T> regionToData, final int chunkToRegionShift, final Iterable<Entity> entities) {
        for (final Entity passenger : entities) {
            final Entity vehicle = passenger.getVehicle();
            if (vehicle == null
                || SplitFallback.owner(regionToData, chunkToRegionShift, passenger) == SplitFallback.owner(regionToData, chunkToRegionShift, vehicle)) {
                continue;
            }
            passenger.unlinkVehicle();
            RegionCounters.SEPARATED_RIDERS.increment();
            final long skipped = LOGS.acquire("riders");
            if (skipped >= 0L) {
                LOGGER.warn("乘客與載具相距太遠，區域分割時已解除乘坐。乘客：{}。載具：{}（同類訊息先前略過 {} 次）",
                    SplitFallback.describe(passenger), SplitFallback.describe(vehicle), skipped);
            }
        }
    }
}
