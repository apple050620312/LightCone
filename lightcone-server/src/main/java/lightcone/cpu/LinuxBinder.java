package lightcone.cpu;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.util.BitSet;

/** 直接呼叫 Linux 的 {@code sched_getaffinity} 與 {@code sched_setaffinity}。 */
final class LinuxBinder implements ThreadBinder {

    /** 足夠 8192 個處理器。讀取時緩衝區不可以比系統支援的數量小。 */
    private static final int BYTES = 1024;

    private final MethodHandle get;
    private final MethodHandle set;
    private final StructLayout stateLayout = Linker.Option.captureStateLayout();
    private final VarHandle errno = this.stateLayout.varHandle(MemoryLayout.PathElement.groupElement("errno"));

    /** @throws RuntimeException 系統沒有這兩個函式，或不允許呼叫原生函式 */
    LinuxBinder() {
        final Linker linker = Linker.nativeLinker();
        final FunctionDescriptor signature = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS);
        final Linker.Option capture = Linker.Option.captureCallState("errno");
        this.get = linker.downcallHandle(linker.defaultLookup().findOrThrow("sched_getaffinity"), signature, capture);
        this.set = linker.downcallHandle(linker.defaultLookup().findOrThrow("sched_setaffinity"), signature, capture);
    }

    @Override
    public BitSet get(final long thread) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            final MemorySegment mask = arena.allocate(BYTES, Long.BYTES);
            this.call(this.get, arena, thread, BYTES, mask, "讀取");
            return BitSet.valueOf(mask.toArray(ValueLayout.JAVA_LONG));
        }
    }

    @Override
    public void set(final long thread, final BitSet cpus) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            final long[] words = cpus.toLongArray();
            final MemorySegment mask = arena.allocateFrom(ValueLayout.JAVA_LONG, words);
            this.call(this.set, arena, thread, (long)words.length * Long.BYTES, mask, "設定");
        }
    }

    private void call(final MethodHandle function, final Arena arena, final long thread, final long size, final MemorySegment mask, final String what) throws IOException {
        final MemorySegment state = arena.allocate(this.stateLayout);
        final int result;
        try {
            result = (int)function.invokeExact(state, (int)thread, size, mask);
        } catch (final Throwable ex) {
            throw new IOException("無法呼叫系統函式", ex);
        }
        if (result != 0) {
            throw new IOException("無法" + what + "執行緒 " + thread + " 可用的處理器，錯誤碼 " + (int)this.errno.get(state, 0L));
        }
    }
}
