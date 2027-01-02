package lightcone.plugin;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.destroystokyo.paper.event.server.ServerExceptionEvent;
import java.util.Arrays;
import lightcone.config.LightConeConfig;
import org.bukkit.event.Event;

/**
 * 外掛在事件裡做的事又觸發事件，一直重複的話會把堆疊用完。用完的位置每次不同，剛好在核心改到一半的地方時，例如區塊的票券只
 * 登記了一半，之後整台伺服器都會停住。
 *
 * <p>所以事件疊了很多層之後，每次通知外掛之前先確認剩下的堆疊還很多。不夠時不通知，當成外掛丟出 {@link StackOverflowError}，
 * 和外掛執行到一半用完堆疊的結果相同，只是一定停在核心還沒有改任何東西的地方。
 */
public final class NestedEvents {

    /** 平常的事件很少疊超過三層。這麼多層以內不確認，只有加一和減一。 */
    static final int UNCHECKED = 8;
    /** 每層至少 512 位元組，合計 128 KB 左右：夠核心做完一件事並寫下錯誤，也夠第一次使用某個類別時把它準備好。 */
    private static final int LEVELS = 224;
    /** 回報錯誤的事件留一半就好，監聽它的外掛才收得到。 */
    private static final int REPORT_LEVELS = LEVELS / 2;
    /** 紀錄裡保留這麼多層，足夠看出是哪些事件一直重複。 */
    private static final int KEPT_FRAMES = 100;

    private NestedEvents() {}

    /** @return 之後要交給 {@link #exit}。負數表示堆疊不夠，這次不可以通知外掛，也不必呼叫 {@code exit} */
    public static int enter(final Event event) {
        if (!(Thread.currentThread() instanceof TickThread thread)) {
            return 0;
        }
        final PluginContext context = thread.lightcone$plugins;
        final int nested = context.events;
        if (nested >= UNCHECKED && LightConeConfig.get().crashProtection.stopEndlessEvents()
            && !StackRoom.has(event instanceof ServerExceptionEvent ? REPORT_LEVELS : LEVELS, ++context.turns)) {
            return -1;
        }
        context.events = nested + 1;
        return nested;
    }

    /** 直接設回原本的層數，不是減一：裡面有哪一層因為堆疊用完而沒有減到，到這裡也會改正。 */
    public static void exit(final int nested) {
        if (Thread.currentThread() instanceof TickThread thread) {
            thread.lightcone$plugins.events = nested;
        }
    }

    /** @return 這條區域執行緒正在通知外掛，核心觸發事件的那個動作還沒做完 */
    public static boolean isInside() {
        return Thread.currentThread() instanceof TickThread thread && thread.lightcone$plugins.events != 0;
    }

    /** 沒有通知外掛時，當成是外掛丟出這個例外。 */
    public static StackOverflowError failure() {
        final int nested = Thread.currentThread() instanceof TickThread thread ? thread.lightcone$plugins.events : 0;
        final StackOverflowError failure = new StackOverflowError(
            "事件裡一直觸發下一個事件，已經疊了 " + nested + " 層，剩下的堆疊不夠，所以這次沒有通知外掛"
        );
        final StackTraceElement[] trace = failure.getStackTrace();
        if (trace.length > KEPT_FRAMES) {
            failure.setStackTrace(Arrays.copyOf(trace, KEPT_FRAMES));
        }
        return failure;
    }
}
