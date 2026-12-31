package lightcone.entity;

import lightcone.config.LightConeConfig;

/**
 * 每個實體都會經過的開關，來自 {@code entities}、{@code parallel} 與 {@code scoreboards} 設定。
 *
 * <p>這些位置每個 tick 會經過上萬次，所以啟動時就固定成常數，關閉的路徑不會留下任何成本。
 */
public final class EntitySwitches {

    private static final LightConeConfig.Entities CONFIG = LightConeConfig.get().entities;

    public static final boolean sectionBoxes = CONFIG.sectionBoxes();
    public static final boolean sensorSort = CONFIG.sensorSort();
    public static final boolean targetSearch = CONFIG.targetSearch();
    public static final boolean brainSteps = CONFIG.brainSteps();
    public static final boolean poiSearch = CONFIG.poiSearch();
    public static final boolean pathfinding = LightConeConfig.get().parallel.pathfinding();

    /** 隊伍的效果，登入時也送出計分板。關閉時每個實體都當作沒有隊伍。 */
    public static final boolean teamEffects = LightConeConfig.get().scoreboards.teamEffects();

    private EntitySwitches() {}
}
