package lightcone.entity;

import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.LivingEntity;

/**
 * 生命值的同步資料，每次改變時同時記在生物身上。伺服器和外掛一直在問生物是否活著，從同步資料查要依序經過四個物件，
 * 生物很多時大部分的時間都在等記憶體。
 *
 * <p>不論透過哪個方法改變生命值，最後都會經過 {@link #setValue}，所以兩邊一定相同。
 */
public final class HealthItem extends SynchedEntityData.DataItem<Float> {

    private final LivingEntity owner;

    public HealthItem(final EntityDataAccessor<Float> accessor, final Float value, final LivingEntity owner) {
        super(accessor, value);
        this.owner = owner;
        this.remember(value);
    }

    @Override
    public void setValue(final Float value) {
        super.setValue(value);
        this.remember(value);
    }

    /** 外掛可能替同一隻生物另外做一份同步資料，那一份的值不可以蓋掉生物真正在用的。 */
    private void remember(final Float value) {
        final SynchedEntityData used = this.owner.getEntityData();
        if (used == null || used.getItem(this.getAccessor()) == this) { // 正在建立生物時還沒有
            this.owner.lightcone$health = value;
        }
    }
}
