package lightcone.cpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class CpuTopologyTest {

    @Test
    void 清單包含不存在的處理器時只用存在的() throws IOException {
        final Map<String, String> files = ryzen("0-127");
        files.put("/sys/devices/system/cpu/online", "0-31\n");
        assertEquals(32, CpuTopology.read(files::get).cpuCount());
        assertEquals(2, CpuTopology.read(files::get).cacheCount());
    }

    private static final String CPU = "/sys/devices/system/cpu/cpu";

    /** 16 顆核心、32 執行緒、兩組 L3，編號方式和 Ryzen 9 在 Linux 上相同：0 和 16 是同一顆核心。 */
    private static Map<String, String> ryzen(final String allowed) {
        final Map<String, String> files = new HashMap<>();
        files.put("/proc/self/status", "Name:\tjava\nThreads:\t120\nCpus_allowed:\tffffffff\nCpus_allowed_list:\t" + allowed + "\nMems_allowed:\t1\nMems_allowed_list:\t0\n");
        for (int cpu = 0; cpu < 32; ++cpu) {
            final int core = cpu % 16;
            final String siblings = core + "," + (core + 16) + "\n";
            files.put(CPU + cpu + "/topology/thread_siblings_list", siblings);
            for (int index = 0; index < 3; ++index) {
                files.put(CPU + cpu + "/cache/index" + index + "/level", index == 2 ? "2\n" : "1\n");
                files.put(CPU + cpu + "/cache/index" + index + "/shared_cpu_list", siblings);
            }
            files.put(CPU + cpu + "/cache/index3/level", "3\n");
            files.put(CPU + cpu + "/cache/index3/shared_cpu_list", core < 8 ? "0-7,16-23\n" : "8-15,24-31\n");
        }
        files.put("/sys/devices/system/node/online", "0\n");
        files.put("/sys/devices/system/node/node0/cpulist", "0-31\n");
        return files;
    }

    @Test
    void 分出實體核心與兩組L3() throws IOException {
        final CpuTopology topology = CpuTopology.read(ryzen("0-31")::get);
        assertEquals(16, topology.cores().size());
        assertEquals(32, topology.cpuCount());
        assertEquals(2, topology.cacheCount());
        assertEquals(1, topology.nodeCount());
        assertEquals(new CpuTopology.Core(List.of(0, 16), 0, 0), topology.cores().get(0));
        assertEquals(new CpuTopology.Core(List.of(15, 31), 8, 0), topology.cores().get(15));
    }

    @Test
    void 只使用允許的處理器() throws IOException {
        // 容器分到第二組 L3 的四顆核心，其中一顆只有一個執行緒
        final CpuTopology topology = CpuTopology.read(ryzen("8-11,24-26")::get);
        assertEquals(List.of(
            new CpuTopology.Core(List.of(8, 24), 8, 0),
            new CpuTopology.Core(List.of(9, 25), 8, 0),
            new CpuTopology.Core(List.of(10, 26), 8, 0),
            new CpuTopology.Core(List.of(11), 8, 0)), topology.cores());
        // 只分到每顆核心的第二個執行緒
        assertEquals(List.of(new CpuTopology.Core(List.of(16), 0, 0)), CpuTopology.read(ryzen("16")::get).cores());
    }

    @Test
    void 虛擬機沒有L3與NUMA資料時仍可使用() throws IOException {
        final Map<String, String> files = ryzen("0-3");
        files.keySet().removeIf(path -> path.contains("/index3/") || path.contains("/node/"));
        final CpuTopology topology = CpuTopology.read(files::get);
        assertEquals(4, topology.cores().size());
        assertEquals(0, topology.cacheCount());
        assertEquals(0, topology.nodeCount());
        assertEquals(CpuTopology.UNKNOWN, topology.cores().get(0).cache());
    }

    @Test
    void 兩個NUMA節點() throws IOException {
        final Map<String, String> files = ryzen("0-31");
        files.put("/sys/devices/system/node/online", "0,2\n");
        files.put("/sys/devices/system/node/node0/cpulist", "0-7,16-23\n");
        files.put("/sys/devices/system/node/node2/cpulist", "8-15,24-31\n");
        final CpuTopology topology = CpuTopology.read(files::get);
        assertEquals(2, topology.nodeCount());
        assertEquals(2, topology.cores().get(8).node());
    }

    @Test
    void 資料不完整或矛盾時不猜測() {
        assertThrows(IOException.class, () -> CpuTopology.read(path -> null));
        final Map<String, String> noAllowed = ryzen("0-31");
        noAllowed.put("/proc/self/status", "Name:\tjava\n");
        assertThrows(IOException.class, () -> CpuTopology.read(noAllowed::get));
        assertThrows(IOException.class, () -> CpuTopology.read(ryzen("")::get));

        final Map<String, String> missing = ryzen("0-31");
        missing.remove(CPU + "5/topology/thread_siblings_list");
        // 5 會跟著它的兄弟 21 一起讀到，所以要從它自己開始讀才會發現
        assertTrue(assertThrows(IOException.class, () -> CpuTopology.read(missing::get)).getMessage().contains("cpu5"));

        final Map<String, String> wrong = ryzen("0-31");
        wrong.put(CPU + "3/topology/thread_siblings_list", "2,3\n");
        assertThrows(IOException.class, () -> CpuTopology.read(wrong::get));
        wrong.put(CPU + "3/topology/thread_siblings_list", "19\n");
        assertThrows(IOException.class, () -> CpuTopology.read(wrong::get));
    }

    @Test
    void 解析處理器清單() throws IOException {
        assertEquals("{0, 1, 2, 3, 8, 10, 11}", CpuTopology.parseList("0-3,8,10-11\n").toString());
        assertEquals("{}", CpuTopology.parseList("\n").toString());
        for (final String bad : List.of("a", "1-", "-1", "3-1", "1,,2", "0-99999999", "99999999999")) {
            assertThrows(IOException.class, () -> CpuTopology.parseList(bad), bad);
        }
    }
}
