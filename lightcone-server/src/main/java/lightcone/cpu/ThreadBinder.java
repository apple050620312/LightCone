package lightcone.cpu;

import java.io.IOException;
import java.util.BitSet;

/** 讀取與設定一條執行緒可以使用哪些處理器。執行緒編號是作業系統的，不是 {@link Thread#threadId()}。 */
interface ThreadBinder {

    BitSet get(long thread) throws IOException;

    /** 之後這條執行緒建立的新執行緒也會繼承同樣的範圍。 */
    void set(long thread, BitSet cpus) throws IOException;

    /** 這個程序目前可以使用的處理器，執行中可能被容器或面板改變。程序最初的那條執行緒從不綁定，所以看它的範圍。 */
    default BitSet allowed() throws IOException {
        return this.get(ProcessHandle.current().pid());
    }
}
