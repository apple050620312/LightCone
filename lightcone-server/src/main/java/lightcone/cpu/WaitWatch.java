package lightcone.cpu;

import java.util.HashMap;
import java.util.Map;

/**
 * 綁定的執行緒是不是一直等不到 CPU。只做計算。
 *
 * <p>綁定之後，被別的程式占住的核心不會自動避開，所以有一條執行緒連續幾秒都在等就要全部解除。
 * 解除後過一段時間再試，每次又失敗就等更久。
 */
final class WaitWatch {

    /** 等待占了這個比例的時間。用不到綁定的負載，喚醒的延遲加起來也遠低於這個值。 */
    static final double HIGH_WAIT = 0.15;
    /** 連續幾次檢查都過高才解除，避免短暫的尖峰。 */
    static final int HIGH_ROUNDS = 3;
    static final int FIRST_COOLDOWN = 60;
    static final int MAX_COOLDOWN = 960;
    /** 連續這麼多次都正常，下次的等待時間就重新由最短開始。 */
    static final int STABLE_ROUNDS = 600;

    private final Map<Long, Integer> highRounds = new HashMap<>();
    private int cooldown = FIRST_COOLDOWN;
    private int remaining;
    private int stable;

    /** 解除期間每次檢查呼叫一次。 @return 可以再試了 */
    boolean retry() {
        return --this.remaining <= 0;
    }

    /**
     * 綁定期間每次檢查呼叫一次。
     *
     * @param waits 每條執行緒這段時間有多少比例在等 CPU
     * @return 要解除時，等最久的執行緒的比例；不必解除時是 0
     */
    double check(final Map<Long, Double> waits) {
        this.highRounds.keySet().retainAll(waits.keySet());
        double worst = 0.0;
        for (final Map.Entry<Long, Double> wait : waits.entrySet()) {
            if (wait.getValue() < HIGH_WAIT) {
                this.highRounds.remove(wait.getKey());
            } else if (this.highRounds.merge(wait.getKey(), 1, Integer::sum) >= HIGH_ROUNDS) {
                worst = Math.max(worst, wait.getValue());
            }
        }
        if (worst > 0.0) {
            this.highRounds.clear();
            this.remaining = this.cooldown;
            this.cooldown = Math.min(MAX_COOLDOWN, this.cooldown * 2);
            this.stable = 0;
        } else if (++this.stable >= STABLE_ROUNDS) {
            this.cooldown = FIRST_COOLDOWN;
        }
        return worst;
    }

    int cooldown() {
        return this.remaining;
    }
}
