package lightcone.entity;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.IdMap;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.attribute.EnvironmentAttributeMap;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.attribute.modifier.AttributeModifier;
import net.minecraft.world.attribute.modifier.MobSpawnSettingsModifier;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpawnCostsTest {

    private static List<Biome> vanilla;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        final HolderLookup.RegistryLookup<Biome> biomes = VanillaRegistries.createWorldLookup().lookupOrThrow(Registries.BIOME);
        vanilla = biomes.listElements().map(biome -> biome.value()).toList();
    }

    @Test
    void 原版只有四種生物有生成成本() {
        assertEquals(Set.of(EntityTypes.GHAST, EntityTypes.SKELETON, EntityTypes.ENDERMAN, EntityTypes.STRIDER), possible(MobSpawnSettings.EMPTY, vanilla));
    }

    @Test
    void 不在清單裡的種類在每個生態域都沒有成本() {
        final List<Biome> biomes = new ArrayList<>(vanilla);
        biomes.add(biome(MobSpawnSettingsModifier.overlay(), cost(EntityTypes.ZOMBIE)));
        biomes.add(biome(AttributeModifier.override(), cost(EntityTypes.COW)));
        for (final MobSpawnSettings base : List.of(MobSpawnSettings.EMPTY, cost(EntityTypes.BAT))) {
            final Set<EntityType<?>> possible = possible(base, biomes);
            final Set<EntityType<?>> found = new HashSet<>(base.allSpawnCosts().keySet());
            for (final Biome biome : biomes) {
                found.addAll(biome.getAttributes().applyModifier(EnvironmentAttributes.NATURAL_MOB_SPAWNS, base).allSpawnCosts().keySet());
            }
            assertEquals(found, possible);
            assertTrue(possible.contains(EntityTypes.ZOMBIE) && possible.contains(EntityTypes.COW));
        }
    }

    /** 正常的資料包寫不出這種疊加方式，只有外掛用反射改得到。 */
    @Test
    void 不認得的疊加方式要每一隻都查() throws ReflectiveOperationException {
        final AttributeModifier<MobSpawnSettings, MobSpawnSettings> unknown = new MobSpawnSettingsModifier() {
            @Override
            public MobSpawnSettings apply(final MobSpawnSettings first, final MobSpawnSettings second) {
                return cost(EntityTypes.PIG);
            }
        };
        final var constructor = EnvironmentAttributeMap.class.getDeclaredConstructor(Map.class);
        constructor.setAccessible(true);
        final Biome biome = biome(MobSpawnSettingsModifier.overlay(), MobSpawnSettings.EMPTY);
        final var field = Biome.class.getDeclaredField("attributes");
        field.setAccessible(true);
        field.set(biome, constructor.newInstance(Map.of(EnvironmentAttributes.NATURAL_MOB_SPAWNS, new EnvironmentAttributeMap.Entry<>(MobSpawnSettings.EMPTY, unknown))));
        assertNull(possible(MobSpawnSettings.EMPTY, List.of(biome)));
    }

    @Test
    void 來源或生態域不同時要重算() {
        final IdMap<Biome> biomes = map(new ArrayList<>(vanilla));
        final SpawnCosts.Known known = new SpawnCosts.Known(MobSpawnSettings.EMPTY, biomes, biomes.size(), Set.of());
        assertTrue(known.isFor(MobSpawnSettings.EMPTY, biomes));
        assertFalse(known.isFor(cost(EntityTypes.BAT), biomes));
        assertFalse(known.isFor(MobSpawnSettings.EMPTY, map(vanilla)));
        final List<Biome> growing = new ArrayList<>(vanilla);
        final IdMap<Biome> live = map(growing);
        final SpawnCosts.Known before = new SpawnCosts.Known(MobSpawnSettings.EMPTY, live, live.size(), Set.of());
        growing.add(biome(MobSpawnSettingsModifier.overlay(), cost(EntityTypes.ZOMBIE))); // 外掛執行中新增
        assertFalse(before.isFor(MobSpawnSettings.EMPTY, live));
    }

    private static MobSpawnSettings cost(final EntityType<?> type) {
        return new MobSpawnSettings.Builder().addMobSpawnCost(type, 0.7, 0.15).build();
    }

    private static Biome biome(final AttributeModifier<MobSpawnSettings, MobSpawnSettings> modifier, final MobSpawnSettings settings) {
        return new Biome.BiomeBuilder().hasPrecipitation(false).temperature(1.0F).downfall(0.0F)
            .specialEffects(new BiomeSpecialEffects.Builder().waterColor(1).build())
            .putAttributes(EnvironmentAttributeMap.builder().modify(EnvironmentAttributes.NATURAL_MOB_SPAWNS, modifier, settings))
            .generationSettings(BiomeGenerationSettings.EMPTY).build();
    }

    private static Set<EntityType<?>> possible(final MobSpawnSettings base, final List<Biome> biomes) {
        return SpawnCosts.possibleTypes(base, map(biomes));
    }

    private static IdMap<Biome> map(final List<Biome> biomes) {
        return new IdMap<>() {
            @Override
            public int getId(final Biome biome) {
                return biomes.indexOf(biome);
            }

            @Override
            public Biome byId(final int id) {
                return biomes.get(id);
            }

            @Override
            public int size() {
                return biomes.size();
            }

            @Override
            public java.util.Iterator<Biome> iterator() {
                return biomes.iterator();
            }
        };
    }
}
