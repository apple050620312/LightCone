package lightcone.recipe;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipePropertySet;
import net.minecraft.world.item.crafting.SelectableRecipe;
import net.minecraft.world.item.crafting.StonecutterRecipe;

/**
 * 由配方整理出來的資料。
 *
 * @param version 整理時配方改過幾次；和現在不同就要重新整理
 * @param learnable 配方手冊可以學會的配方
 * @param propertySets 熔爐、鍛造台、釀造台等欄位接受哪些物品
 * @param stonecutter 切石機的配方
 * @param displays 配方手冊顯示的項目，位置就是送給玩家的編號
 * @param displaysByRecipe 同樣的項目，依配方分組
 */
public record RecipeIndex(
    int version,
    Collection<RecipeHolder<?>> learnable,
    Map<ResourceKey<RecipePropertySet>, RecipePropertySet> propertySets,
    SelectableRecipe.SingleInputSet<StonecutterRecipe> stonecutter,
    List<RecipeManager.ServerDisplayInfo> displays,
    Map<ResourceKey<Recipe<?>>, List<RecipeManager.ServerDisplayInfo>> displaysByRecipe
) {

    /** 啟動時還沒有決定啟用哪些功能，只有可以學會的配方。 */
    public RecipeIndex(final int version, final Collection<RecipeHolder<?>> learnable) {
        this(version, learnable, Map.of(), SelectableRecipe.SingleInputSet.empty(), List.of(), Map.of());
    }

    /** 整理失敗時沿用原本的內容。 */
    public RecipeIndex withVersion(final int version) {
        return new RecipeIndex(version, this.learnable, this.propertySets, this.stonecutter, this.displays, this.displaysByRecipe);
    }

    /** 不知道啟用哪些功能時，其他資料維持原本的。外掛一次加入很多配方時，會暫時把它清成 {@code null} 來避免每次都重送。 */
    public RecipeIndex withLearnable(final int version, final Collection<RecipeHolder<?>> learnable) {
        return new RecipeIndex(version, learnable, this.propertySets, this.stonecutter, this.displays, this.displaysByRecipe);
    }
}
