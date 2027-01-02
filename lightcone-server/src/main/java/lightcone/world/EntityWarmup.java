package lightcone.world;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;

/**
 * 外掛列出整個世界的實體之前，先把每個實體要看的欄位各讀一次。
 *
 * <p>那些資料大多在別的核心的快取裡，逐個判斷時每一個都要等。單純讀取沒有先後關係，處理器可以同時等很多個。
 * 這裡讀到的值不拿來判斷，所以不影響結果。
 */
public final class EntityWarmup {

    /** 只是讓上面的讀取不會被編譯器省略。 */
    private static int sink;

    private EntityWarmup() {}

    public static void touch(final Entity[] entities) {
        int seen = 0;
        for (final Entity entity : entities) {
            if (entity.valid) {
                seen++;
            }
            if (entity.lightcone$parked) {
                seen++;
            }
            if (entity.isRemoved()) {
                seen++;
            }
            if (entity instanceof LivingEntity living && living.lightcone$health > 0.0F) {
                seen++;
            }
        }
        for (final Entity entity : entities) {
            if (entity.getBukkitEntity().getHandleRaw() == entity) {
                seen++;
            }
        }
        if (seen == Integer.MIN_VALUE) {
            sink = seen;
        }
    }
}
