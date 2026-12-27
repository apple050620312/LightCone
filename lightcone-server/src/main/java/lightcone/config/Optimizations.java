package lightcone.config;

/**
 * 這次啟動讀到的最佳化開關。關掉時，呼叫端走回原本的程式。
 *
 * <p>設定只在啟動時讀一次，所以這裡每次都看目前的設定，測試重讀設定後也看得到。
 */
public final class Optimizations {

    private Optimizations() {}

    /** 沒有外掛監聽的事件可以不觸發。 */
    public static boolean skipUnheardEvents() {
        return LightConeConfig.get().plugins.skipUnheardEvents();
    }

    /** 自然生怪同一輪可以重用查詢。 */
    public static boolean spawnLookups() {
        return LightConeConfig.get().entities.spawnLookups();
    }

    /** 村莊距離沒有變更時可以不重新傳播。 */
    public static boolean villageDistances() {
        return LightConeConfig.get().entities.villageDistances();
    }

    /** 方塊走訪、碰撞與單段移動可以少建立中間物件。 */
    public static boolean blockSteps() {
        return LightConeConfig.get().entities.blockSteps();
    }

    /** 告示牌內容沒變時可以重用更新資料。 */
    public static boolean reuseSignData() {
        return LightConeConfig.get().network.reuseSignData();
    }

    /** 物品欄同步可以先比對再複製。 */
    public static boolean compareSlotsFirst() {
        return LightConeConfig.get().network.compareSlotsFirst();
    }
}
