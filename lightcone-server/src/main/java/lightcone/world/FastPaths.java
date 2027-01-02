package lightcone.world;

import lightcone.config.LightConeConfig;

/** 結果和原版相同、只是少做白工的項目。啟動時讀一次設定，之後不變。 */
public final class FastPaths {

    /** 計算自然生成的數量時，只有可能有生成成本的種類才查所在的生態域。 */
    public static final boolean MOB_COUNTS = LightConeConfig.get().performance.mobCounts();
    /** 查生態域時直接使用已經完整載入的區塊。 */
    public static final boolean BIOME_LOOKUP = LightConeConfig.get().performance.biomeLookup();
    /** 實體碰到的方塊沒有記錄任何效果時，不整理效果的清單。 */
    public static final boolean BLOCK_EFFECTS = LightConeConfig.get().performance.blockEffects();

    /** 實體經過的方塊全部不會影響實體時，不逐格檢查。 */
    public static final boolean HARMLESS_BLOCKS = LightConeConfig.get().performance.harmlessBlocks();
    /** 生物自己記住目前的生命值，不必每次都從同步資料查。 */
    public static final boolean HEALTH_LOOKUP = LightConeConfig.get().performance.healthLookup();

    /** 外掛存在實體、區塊等物件上的資料，沒有的鍵不必查表。 */
    public static final boolean DATA_LOOKUP = LightConeConfig.get().performance.dataLookup();
    /** 外掛列出整個世界的實體之前，先把要看的欄位各讀一次。 */
    public static final boolean ENTITY_LISTS = LightConeConfig.get().performance.entityLists();

    private FastPaths() {}
}
