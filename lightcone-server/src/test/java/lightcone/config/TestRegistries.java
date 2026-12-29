package lightcone.config;

import net.minecraft.core.RegistryAccess;
import net.minecraft.world.flag.FeatureFlags;
import org.bukkit.support.RegistryHelper;

/** 用到標籤、附魔這類資料包內容的單元測試使用。同一個 JVM 只能載入一次，所以每個測試類別都從這裡取得。 */
public final class TestRegistries {

    private static boolean loaded;

    private TestRegistries() {}

    public static synchronized RegistryAccess prepare() {
        if (!loaded) {
            RegistryHelper.setup(FeatureFlags.VANILLA_SET);
            loaded = true;
        }
        return RegistryHelper.registryAccess();
    }
}
