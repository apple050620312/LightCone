package lightcone.recipe;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.serialization.Lifecycle;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;
import lightcone.config.LightConeConfig;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.ShapelessRecipe;
import net.minecraft.world.item.crafting.StonecutterRecipe;
import net.minecraft.world.item.crafting.display.RecipeDisplay;
import net.minecraft.world.item.crafting.display.RecipeDisplayId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 外掛自己寫的配方可能有問題，不可以影響其他配方，也不可以讓正在查詢的人收到例外。 */
class RecipeManagerTest {

    @TempDir
    static Path dir;

    /** 說明自己的時候才出錯的配方。 */
    private static final class Custom extends ShapelessRecipe {

        private final Supplier<List<RecipeDisplay>> display;

        private Custom(final Supplier<List<RecipeDisplay>> display) {
            super(
                new Recipe.CommonInfo(true), new CraftingRecipe.CraftingBookInfo(CraftingBookCategory.MISC, "測試"),
                new ItemStackTemplate(Items.DIAMOND), List.of(Ingredient.of(Items.DIRT)));
            this.display = display;
        }

        @Override
        public List<RecipeDisplay> display() {
            final List<RecipeDisplay> custom = this.display.get();
            return custom == List.<RecipeDisplay>of() ? super.display() : custom;
        }
    }

    @BeforeAll
    static void setup() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterAll
    static void restore() {
        LightConeConfig.load(dir.resolve("defaults.yml"));
    }

    private static void merge(final boolean merge) throws IOException {
        LightConeConfig.load(Files.writeString(dir.resolve("lightcone.yml"), "plugins:\n  merge-recipe-updates: " + merge + "\n"));
    }

    private static RecipeManager manager() {
        final MappedRegistry<Recipe<?>> recipes = new MappedRegistry<>(Registries.RECIPE, Lifecycle.stable());
        Registry.register(recipes, key("stonecutting"), new StonecutterRecipe(
            new Recipe.CommonInfo(true), Ingredient.of(Items.STONE), new ItemStackTemplate(Items.STONE_SLAB)));
        Registry.register(recipes, key("crafting"), new Custom(List::of));
        final RecipeManager manager = new RecipeManager(HolderLookup.Provider.create(Stream.of(recipes.freeze())));
        manager.finalizeRecipeLoading(FeatureFlags.VANILLA_SET);
        assertEquals(1, displays(manager, "crafting"));
        return manager;
    }

    private static ResourceKey<Recipe<?>> key(final String name) {
        return ResourceKey.create(Registries.RECIPE, Identifier.fromNamespaceAndPath("test", name));
    }

    private static void add(final RecipeManager manager, final String name, final Supplier<List<RecipeDisplay>> display) {
        manager.recipes.addRecipe(new RecipeHolder<>(key(name), new Custom(display)));
    }

    private static int displays(final RecipeManager manager, final String name) {
        final List<Object> found = new ArrayList<>();
        manager.listDisplaysForRecipe(key(name), found::add);
        return found.size();
    }

    @Test
    void 有問題的配方跳過而其他配方照常整理() throws IOException {
        merge(true);
        final RecipeManager manager = manager();
        final int properties = manager.getSynchronizedItemProperties().size();
        add(manager, "exception", () -> {
            throw new IllegalStateException("外掛的配方出錯");
        });
        add(manager, "error", () -> {
            throw new AbstractMethodError("外掛是用舊版編譯的");
        });
        add(manager, "nothing", () -> null);
        add(manager, "good", List::of);
        assertDoesNotThrow(() -> manager.finalizeRecipeLoading(FeatureFlags.VANILLA_SET));
        assertEquals(1, displays(manager, "good"));
        for (final String broken : List.of("exception", "error", "nothing")) {
            assertEquals(0, displays(manager, broken));
            assertTrue(manager.byKey(key(broken)).isPresent());
        }
        assertEquals(properties, manager.getSynchronizedItemProperties().size());
        // 送給玩家的編號就是位置，跳過之後仍要連續
        for (int i = 0; i < 3; ++i) {
            assertEquals(i, manager.getRecipeFromDisplay(new RecipeDisplayId(i)).display().id().index());
        }
        assertNull(manager.getRecipeFromDisplay(new RecipeDisplayId(3)));
    }

    @Test
    void 關閉合併時由加入的外掛收到例外而查詢的人不受影響() throws IOException {
        merge(false);
        final RecipeManager manager = manager();
        add(manager, "exception", () -> {
            throw new IllegalStateException("外掛的配方出錯");
        });
        assertThrows(IllegalStateException.class, () -> manager.finalizeRecipeLoading(FeatureFlags.VANILLA_SET));
        assertDoesNotThrow(() -> manager.getSynchronizedItemProperties());
        assertFalse(manager.getSynchronizedStonecutterRecipes().entries().isEmpty());
    }

    @Test
    void 只列出上次整理之後加入而且還在的配方() throws IOException {
        merge(true);
        final RecipeManager manager = manager();
        assertEquals(List.of(), manager.recipes.lightcone$takeAdded());
        add(manager, "first", List::of);
        add(manager, "removed", List::of);
        add(manager, "second", List::of);
        add(manager, "direct", List::of);
        manager.recipes.removeRecipe(key("removed"));
        manager.recipes.byKey.remove(key("direct")); // 有的外掛直接改內容
        manager.recipes.removeRecipe(key("crafting"));
        assertEquals(List.of(key("first"), key("second")), manager.recipes.lightcone$takeAdded().stream().map(RecipeHolder::id).toList());
        assertEquals(List.of(), manager.recipes.lightcone$takeAdded());
    }

    @Test
    void 整份整理之後不再列出先前加入的配方() throws IOException {
        merge(true);
        final RecipeManager manager = manager();
        add(manager, "bad", () -> {
            throw new IllegalStateException("測試");
        });
        manager.finalizeRecipeLoading(FeatureFlags.VANILLA_SET);
        assertEquals(List.of(), manager.recipes.lightcone$takeAdded());
        assertEquals(1, displays(manager, "crafting"));
        assertEquals(0, displays(manager, "bad"));
    }
}
