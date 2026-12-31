package io.papermc.paper.threadedregions.scheduler;

/** 模擬區域排程的工作：等待時由類別所在的套件判斷外掛是不是直接從排程執行。 */
public final class ScheduledWork {

    private ScheduledWork() {}

    public static void run(final Runnable work) {
        work.run();
    }
}
