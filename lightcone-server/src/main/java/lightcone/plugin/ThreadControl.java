package lightcone.plugin;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/** 時間、睡眠與查鎖擁有者；抽出來是為了讓測試換成可重播的排程。 */
interface ThreadControl {

    long NO_OWNER = -1;
    String UNKNOWN_LOCK = "不明";

    long nanoTime();

    /** 空轉到條件成立或時間用完；回傳條件是否成立。 */
    boolean spin(BooleanSupplier awake, long nanos);

    /** 可能提早醒來；執行緒被中斷時會立刻回來。 */
    void park(long nanos);

    void unpark(Thread thread);

    /** 該執行緒正在等的鎖由誰持有；沒有在等鎖、會自己醒來或查不到時是 {@link #NO_OWNER}。 */
    long lockOwner(long threadId);

    /** 該執行緒目前的呼叫堆疊，最近的呼叫在最前面。 */
    default StackTraceElement[] stack(Thread thread) {
        return thread.getStackTrace();
    }

    /** 該執行緒正在等的鎖的類別，只供診斷。 */
    default String lockName(long threadId) {
        ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(threadId);
        return info == null || info.getLockInfo() == null ? UNKNOWN_LOCK : info.getLockInfo().getClassName();
    }

    ThreadControl SYSTEM = new ThreadControl() {

        private final ThreadMXBean threads = ManagementFactory.getThreadMXBean();

        {
            // JDK 第一次查詢時還要準備一些東西。等到堆疊快用完時才做會失敗，而且之後每次查詢都會失敗。
            // 鎖的名稱只有查到正在等待的執行緒才會用到，所以要找一條正在等的來查
            final Thread waiting = Thread.ofPlatform().daemon().name("lightcone-lock-query").start(() -> {
                while (!Thread.interrupted()) {
                    LockSupport.park(this);
                }
            });
            final long giveUp = System.nanoTime() + 1_000_000_000L;
            while (this.lockName(waiting.threadId()).equals(UNKNOWN_LOCK) && System.nanoTime() < giveUp) {
                Thread.onSpinWait();
            }
            this.lockOwner(waiting.threadId());
            waiting.interrupt();
        }

        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Override
        public boolean spin(BooleanSupplier awake, long nanos) {
            long start = System.nanoTime();
            do {
                if (awake.getAsBoolean()) {
                    return true;
                }
                // 約每微秒看一次。看得太勤會一直搶走持有者的快取行，處理函式很短時總吞吐量只剩一半
                for (int i = 0; i < 30; i++) {
                    Thread.onSpinWait();
                }
            } while (System.nanoTime() - start < nanos);
            return awake.getAsBoolean();
        }

        @Override
        public void park(long nanos) {
            LockSupport.parkNanos(this, nanos);
        }

        @Override
        public void unpark(Thread thread) {
            LockSupport.unpark(thread);
        }

        @Override
        public long lockOwner(long threadId) {
            ThreadInfo info = threads.getThreadInfo(threadId);
            if (info == null) {
                return NO_OWNER;
            }
            // 有時限的等待會自己醒來，醒來後可能不拿鎖就繼續執行
            return switch (info.getThreadState()) {
                case BLOCKED, WAITING -> info.getLockOwnerId();
                default -> NO_OWNER;
            };
        }
    };
}
