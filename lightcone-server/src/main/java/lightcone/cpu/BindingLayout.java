package lightcone.cpu;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lightcone.cpu.CpuTopology.Core;

/**
 * 每條執行緒可以使用哪些處理器。只做計算。
 *
 * @param regionMasks 第幾條區域執行緒可以使用的處理器
 * @param regionCores 值相同代表兩條區域執行緒共用一顆實體核心
 * @param regionGroups 第幾條區域執行緒屬於哪一組 L3，由 0 開始
 * @param groupMasks 每一組 L3 的處理器。輔助執行緒只分組，不綁到單一核心
 */
public record BindingLayout(List<BitSet> regionMasks, List<Integer> regionCores, List<Integer> regionGroups, List<BitSet> groupMasks) {

    public enum Range {
        /** 整組 L3 的處理器。 */
        L3,
        /** 一顆實體核心的全部執行緒。 */
        CORE
    }

    /** 第幾條輔助執行緒屬於哪一組。 */
    public int helperGroup(final int helper) {
        return helper % this.groupMasks.size();
    }

    /** 第幾條區域執行緒屬於哪一組；重新載入設定後另外建立的執行緒不在表裡，是 -1。 */
    public int regionGroup(final int thread) {
        return thread < this.regionGroups.size() ? this.regionGroups.get(thread) : -1;
    }

    /** 不在表裡的執行緒不綁定，是 {@code null}。 */
    public BitSet mask(final ThreadTimes.Tracked thread) {
        if (thread.kind() != ThreadTimes.Kind.REGION) {
            return this.groupMasks.get(this.helperGroup(thread.index()));
        }
        return thread.index() < this.regionMasks.size() ? this.regionMasks.get(thread.index()) : null;
    }

    /** 執行緒輪流分到各組，前面幾條各自使用不同的核心。 */
    public static BindingLayout create(final CpuTopology topology, final Range range, final int regionThreads) {
        final Map<Integer, List<Core>> byCache = new LinkedHashMap<>();
        topology.cores().forEach(core -> byCache.computeIfAbsent(core.cache(), cache -> new ArrayList<>()).add(core));
        final List<List<Core>> groups = List.copyOf(byCache.values());
        final List<BitSet> groupMasks = groups.stream().map(cores -> {
            final BitSet mask = new BitSet();
            cores.forEach(core -> core.cpus().forEach(mask::set));
            return mask;
        }).toList();

        final List<BitSet> masks = new ArrayList<>();
        final List<Integer> coreIds = new ArrayList<>();
        final List<Integer> groupIds = new ArrayList<>();
        final int[] used = new int[groups.size()];
        for (int thread = 0; thread < regionThreads; ++thread) {
            // 核心數不同時依比例分，一樣滿就選前面的
            int group = 0;
            for (int other = 1; other < used.length; ++other) {
                if ((long)used[other] * groups.get(group).size() < (long)used[group] * groups.get(other).size()) {
                    group = other;
                }
            }
            final List<Core> cores = groups.get(group);
            final Core core = cores.get(used[group]++ % cores.size());
            if (range == Range.CORE) {
                final BitSet mask = new BitSet();
                core.cpus().forEach(mask::set);
                masks.add(mask);
                coreIds.add(topology.cores().indexOf(core));
            } else {
                masks.add(groupMasks.get(group));
                coreIds.add(thread); // 組內由系統安排，當作每條都有自己的核心
            }
            groupIds.add(group);
        }
        return new BindingLayout(Collections.unmodifiableList(masks), List.copyOf(coreIds), List.copyOf(groupIds), groupMasks);
    }
}
