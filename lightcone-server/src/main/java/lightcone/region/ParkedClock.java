package lightcone.region;

import io.papermc.paper.threadedregions.RegionizedServer;
import io.papermc.paper.threadedregions.RegionizedWorldData;

/**
 * 區塊停放當下的時間。停放期間時間照常經過，只是不屬於任何區域。
 *
 * <p>停放前後是同一個區域時，經過的時間就是那個區域的時間，結果和沒有停放完全相同。換了區域時用世界的時間換算，
 * 兩個區域執行得一樣快時也相同。
 */
public record ParkedClock(long clock, long redstoneTime, long currentTick, long worldTime) {

    public static ParkedClock now(final RegionizedWorldData data) {
        return new ParkedClock(data.lightcone$clock, data.getRedstoneGameTime(), RegionizedServer.getCurrentTick(), data.world.lightcone$worldTime());
    }

    /** 記錄在區塊裡的紅石時間要加上這個值，才會是 {@code now} 的時間。 */
    public long redstoneOffset(final ParkedClock now) {
        return now.redstoneTime - this.redstoneTime - this.elapsed(now, now.redstoneTime - this.redstoneTime);
    }

    /** 記錄在區塊裡的 tick 編號要加上這個值。 */
    public long tickOffset(final ParkedClock now) {
        return now.currentTick - this.currentTick - this.elapsed(now, now.currentTick - this.currentTick);
    }

    private long elapsed(final ParkedClock now, final long inRegion) {
        return now.clock == this.clock ? inRegion : Math.max(0L, now.worldTime - this.worldTime);
    }

    /** 還在停放的區塊現在的紅石時間，不需要有所屬區域。 */
    public long redstoneTimeAt(final long worldTime) {
        return this.redstoneTime + Math.max(0L, worldTime - this.worldTime);
    }
}
