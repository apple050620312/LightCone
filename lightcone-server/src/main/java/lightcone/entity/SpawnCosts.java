package lightcone.entity;

import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.Set;
import lightcone.world.FastPaths;
import net.minecraft.core.IdMap;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.attribute.EnvironmentAttributeMap;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.attribute.modifier.AttributeModifier;
import net.minecraft.world.attribute.modifier.MobSpawnSettingsModifier;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.MobSpawnSettings;
import org.jspecify.annotations.Nullable;

/**
 * 計算自然生成的數量時，要查每一隻生物所在的生態域，看牠的種類在那裡有沒有生成成本。原版只有兩個生態域、四種生物有成本，
 * 先找出有哪些種類，其他種類不必查。
 */
public final class SpawnCosts {

    /**
     * 一個世界算過的結果。來源與生態域在世界載入之後就固定，每個區域每個 tick 都重算的話，玩家分散時會占全部 CPU 的 2% 以上。
     * 外掛執行中新增生態域時數量會變，就重算一次。
     */
    public record Known(MobSpawnSettings base, IdMap<Biome> biomes, int count, @Nullable Set<EntityType<?>> types) {

        boolean isFor(final MobSpawnSettings base, final IdMap<Biome> biomes) {
            return this.base == base && this.biomes == biomes && this.count == biomes.size();
        }
    }

    private SpawnCosts() {}

    /** @return 在這個世界的某個地方可能有生成成本的種類；null 代表沒有把握，要每一隻都查 */
    public static @Nullable Set<EntityType<?>> possibleTypes(final ServerLevel level) {
        if (!FastPaths.MOB_COUNTS) {
            return null;
        }
        final MobSpawnSettings base = level.environmentAttributes().lightcone$valueBeforeBiomes(EnvironmentAttributes.NATURAL_MOB_SPAWNS);
        if (base == null) {
            return null;
        }
        final IdMap<Biome> biomes = level.registryAccess().lookupOrThrow(Registries.BIOME);
        Known known = level.lightcone$spawnCosts; // 幾個區域可能同時算，結果都一樣
        if (known == null || !known.isFor(base, biomes)) {
            level.lightcone$spawnCosts = known = new Known(base, biomes, biomes.size(), possibleTypes(base, biomes));
        }
        return known.types();
    }

    /** @param base 還沒有套用生態域之前的值 */
    static @Nullable Set<EntityType<?>> possibleTypes(final MobSpawnSettings base, final IdMap<Biome> biomes) {
        final Set<EntityType<?>> types = new ReferenceOpenHashSet<>(base.allSpawnCosts().keySet());
        for (int id = 0, count = biomes.size(); id < count; ++id) {
            final Biome biome = biomes.byId(id);
            final EnvironmentAttributeMap.Entry<MobSpawnSettings, ?> entry = biome == null ? null : biome.getAttributes().get(EnvironmentAttributes.NATURAL_MOB_SPAWNS);
            if (entry == null) {
                continue;
            }
            // 取代或疊加都只會用到這兩邊寫的成本，其他的做法不知道會算出什麼
            if (!(entry.argument() instanceof final MobSpawnSettings settings)
                || entry.modifier() != AttributeModifier.<MobSpawnSettings>override() && !(entry.modifier() instanceof MobSpawnSettingsModifier.Overlay)) {
                return null;
            }
            if (!settings.allSpawnCosts().isEmpty()) {
                types.addAll(settings.allSpawnCosts().keySet());
            }
        }
        return types;
    }
}
