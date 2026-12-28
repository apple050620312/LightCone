package lightcone.cpu;

import java.io.IOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.function.Function;

/**
 * 這個程序可以使用的實體核心。容器或 cpuset 沒有分給我們的處理器不會出現。
 *
 * @param cores 依編號最小的邏輯處理器排序
 */
public record CpuTopology(List<Core> cores) {

    /** 系統沒有提供這項資料。虛擬機常常讀不到 L3。 */
    public static final int UNKNOWN = -1;

    private static final int MAX_CPU = 1 << 16;
    private static final String CPU = "/sys/devices/system/cpu/cpu";
    private static final String ONLINE = "/sys/devices/system/cpu/online";
    private static final String NODE = "/sys/devices/system/node/";

    /**
     * @param cpus 屬於這顆核心而且可以使用的邏輯處理器，由小到大
     * @param cache 共用同一組 L3 的核心有相同的值，否則是 {@link #UNKNOWN}
     * @param node NUMA 節點，否則是 {@link #UNKNOWN}
     */
    public record Core(List<Integer> cpus, int cache, int node) {}

    public int cpuCount() {
        return this.cores.stream().mapToInt(core -> core.cpus.size()).sum();
    }

    /** L3 的組數；讀不到時是 0。 */
    public int cacheCount() {
        return (int)this.cores.stream().mapToInt(Core::cache).filter(cache -> cache != UNKNOWN).distinct().count();
    }

    public int nodeCount() {
        return (int)this.cores.stream().mapToInt(Core::node).filter(node -> node != UNKNOWN).distinct().count();
    }

    /**
     * 只支援 Linux 的 {@code /proc} 與 {@code /sys}。
     *
     * @param files 路徑對應的內容；檔案不存在或不能讀時回傳 {@code null}
     * @throws IOException 資料不完整或互相矛盾，無法確定哪些處理器屬於同一顆核心
     */
    public static CpuTopology read(final Function<String, String> files) throws IOException {
        final BitSet allowed = allowed(files);
        final List<Core> cores = new ArrayList<>();
        final BitSet seen = new BitSet();
        for (int cpu = allowed.nextSetBit(0); cpu >= 0; cpu = allowed.nextSetBit(cpu + 1)) {
            if (seen.get(cpu)) {
                continue;
            }
            final BitSet siblings = parseList(require(files, CPU + cpu + "/topology/thread_siblings_list"));
            if (!siblings.get(cpu) || siblings.intersects(seen)) {
                throw new IOException("CPU " + cpu + " 的核心資料互相矛盾");
            }
            siblings.and(allowed);
            seen.or(siblings);
            cores.add(new Core(siblings.stream().boxed().toList(), cache(files, cpu), node(files, cpu)));
        }
        return new CpuTopology(List.copyOf(cores));
    }

    private static BitSet allowed(final Function<String, String> files) throws IOException {
        // 主執行緒從不綁定，它的遮罩就是整個程序可以使用的範圍
        for (final String line : require(files, "/proc/self/status").split("\n")) {
            if (line.startsWith("Cpus_allowed_list:")) {
                final BitSet allowed = parseList(line.substring(line.indexOf(':') + 1));
                final String online = files.apply(ONLINE);
                if (online != null) {
                    allowed.and(parseList(online)); // 有些主機的清單包含不存在的處理器
                }
                if (!allowed.isEmpty()) {
                    return allowed;
                }
            }
        }
        throw new IOException("讀不到可以使用的處理器");
    }

    private static int cache(final Function<String, String> files, final int cpu) throws IOException {
        for (int index = 0; ; ++index) {
            final String base = CPU + cpu + "/cache/index" + index;
            final String level = files.apply(base + "/level");
            if (level == null) {
                return UNKNOWN;
            }
            if (level.strip().equals("3")) {
                // 不受可用範圍影響，所以同一組 L3 不論從哪顆核心讀都得到相同的值
                return parseList(require(files, base + "/shared_cpu_list")).nextSetBit(0);
            }
        }
    }

    private static int node(final Function<String, String> files, final int cpu) throws IOException {
        final String online = files.apply(NODE + "online");
        if (online == null) {
            return UNKNOWN;
        }
        final BitSet nodes = parseList(online);
        for (int node = nodes.nextSetBit(0); node >= 0; node = nodes.nextSetBit(node + 1)) {
            final String cpus = files.apply(NODE + "node" + node + "/cpulist");
            if (cpus != null && parseList(cpus).get(cpu)) {
                return node;
            }
        }
        return UNKNOWN;
    }

    private static String require(final Function<String, String> files, final String path) throws IOException {
        final String content = files.apply(path);
        if (content == null) {
            throw new IOException("讀不到 " + path);
        }
        return content;
    }

    /** 解析核心使用的清單格式，例如 {@code 0-7,16-23}。空白代表沒有。 */
    static BitSet parseList(final String text) throws IOException {
        final BitSet ret = new BitSet();
        if (text.isBlank()) {
            return ret;
        }
        for (final String part : text.strip().split(",", -1)) {
            final int dash = part.indexOf('-');
            try {
                final int from = Integer.parseInt(dash < 0 ? part : part.substring(0, dash));
                final int to = dash < 0 ? from : Integer.parseInt(part.substring(dash + 1));
                if (from < 0 || to < from || to >= MAX_CPU) {
                    throw new IOException("處理器清單超出範圍：" + text.strip());
                }
                ret.set(from, to + 1);
            } catch (final NumberFormatException ex) {
                throw new IOException("看不懂的處理器清單：" + text.strip(), ex);
            }
        }
        return ret;
    }
}
