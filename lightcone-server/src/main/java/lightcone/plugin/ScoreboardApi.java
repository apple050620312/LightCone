package lightcone.plugin;

import lightcone.config.LightConeConfig;

/** 外掛的計分板功能，由 {@code plugins.scoreboard-api} 控制。 */
public final class ScoreboardApi {

    private ScoreboardApi() {}

    /**
     * 在 Folia 會丟出例外的方法開頭呼叫。要在任何檢查與等待之前，關閉時才會和 Folia 相同。
     *
     * @throws UnsupportedOperationException 設定關閉，和 Folia 相同
     */
    public static void check() {
        if (!LightConeConfig.get().plugins.scoreboardApi()) {
            throw new UnsupportedOperationException("The scoreboard API is turned off by plugins.scoreboard-api in config/lightcone.yml");
        }
    }
}
