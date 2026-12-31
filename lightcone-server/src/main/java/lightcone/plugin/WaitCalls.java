package lightcone.plugin;

import com.mojang.logging.LogUtils;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/** 把標示支援區域執行緒的外掛停下來等待的呼叫換成 {@link PluginWaits} 的版本，方法參照也算。 */
final class WaitCalls extends ClassVisitor {

    private static final String WAITS = "lightcone/plugin/PluginWaits";
    private static final String CONCURRENT = "java/util/concurrent/";
    private static final String PARKING = "java/util/concurrent/locks/LockSupport";
    private static final byte[] MARK = CONCURRENT.getBytes(StandardCharsets.US_ASCII);
    private static final String GET = "()Ljava/lang/Object;";
    private static final String TIMED_GET = "(JLjava/util/concurrent/TimeUnit;)Ljava/lang/Object;";
    private static final String LATCH = CONCURRENT + "CountDownLatch";
    private static final String FUTURE = CONCURRENT + "Future";
    /** 外掛宣告的型別，以及換過去之後的第一個參數。外掛可能自己帶一份 Guava，所以不能直接用它的型別。 */
    private static final Map<String, String> FUTURES = Map.of(
        FUTURE, FUTURE,
        CONCURRENT + "CompletableFuture", CONCURRENT + "CompletableFuture",
        CONCURRENT + "FutureTask", CONCURRENT + "FutureTask",
        CONCURRENT + "RunnableFuture", CONCURRENT + "RunnableFuture",
        CONCURRENT + "ScheduledFuture", CONCURRENT + "ScheduledFuture",
        CONCURRENT + "RunnableScheduledFuture", CONCURRENT + "RunnableScheduledFuture",
        "com/google/common/util/concurrent/ListenableFuture", FUTURE
    );

    private final boolean[] changed;

    private WaitCalls(final ClassVisitor next, final boolean[] changed) {
        super(Opcodes.ASM9, next);
        this.changed = changed;
    }

    /**
     * 載入標示支援的外掛或它的函式庫時呼叫。不需要改寫時是同一個物件。
     *
     * @param source 只在失敗時顯示
     */
    static byte[] rewrite(final String source, final byte[] bytecode) {
        if (!PluginWaits.isUsed() || !PaperView.contains(bytecode, MARK)) {
            return bytecode;
        }
        try {
            final ClassReader reader = new ClassReader(bytecode);
            final ClassWriter writer = new ClassWriter(reader, 0);
            final boolean[] changed = new boolean[1];
            reader.accept(new WaitCalls(writer, changed), 0);
            return changed[0] ? writer.toByteArray() : bytecode;
        } catch (final RuntimeException e) {
            LogUtils.getClassLogger().warn("無法改寫 {} 的類別，它在區域執行緒上等待時可能和排隊的外掛互相等待", source, e);
            return bytecode;
        }
    }

    /** @return 換過去的描述；不是要換的呼叫時是 {@code null} */
    private static String replaced(final boolean isStatic, final String owner, final String name, final String descriptor) {
        if (isStatic) {
            return owner.equals(PARKING) && name.startsWith("park") ? descriptor : null;
        }
        if (owner.equals(LATCH)) {
            return name.equals("await") ? "(L" + LATCH + ";" + descriptor.substring(1) : null;
        }
        final String first = FUTURES.get(owner);
        final boolean waits = first != null && (name.equals("get") && (descriptor.equals(GET) || descriptor.equals(TIMED_GET))
            || name.equals("join") && descriptor.equals(GET) && owner.equals(CONCURRENT + "CompletableFuture"));
        return waits ? "(L" + first + ";" + descriptor.substring(1) : null;
    }

    @Override
    public MethodVisitor visitMethod(final int access, final String name, final String descriptor, final String signature, final String[] exceptions) {
        final boolean[] changed = this.changed;
        return new MethodVisitor(Opcodes.ASM9, super.visitMethod(access, name, descriptor, signature, exceptions)) {
            @Override
            public void visitMethodInsn(final int opcode, final String owner, final String name, final String descriptor, final boolean isInterface) {
                // 子類別呼叫父類別的版本時不可以換，會變成呼叫自己
                final String replaced = opcode == Opcodes.INVOKESPECIAL ? null : replaced(opcode == Opcodes.INVOKESTATIC, owner, name, descriptor);
                if (replaced == null) {
                    super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                } else {
                    changed[0] = true;
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, WAITS, name, replaced, false);
                }
            }

            @Override
            public void visitInvokeDynamicInsn(final String name, final String descriptor, final Handle bootstrap, final Object... arguments) {
                final Object[] all = arguments.clone();
                final Type[] captured = Type.getArgumentTypes(descriptor);
                for (int i = 0; i < all.length; ++i) {
                    if (all[i] instanceof final Handle call) {
                        final Handle replaced = replace(call, captured);
                        changed[0] |= replaced != call;
                        all[i] = replaced;
                    }
                }
                super.visitInvokeDynamicInsn(name, descriptor, bootstrap, all);
            }
        };
    }

    /** @param captured 建立時就帶進去的參數；帶著物件的方法參照，JDK 要求型別和靜態方法的第一個參數完全相同 */
    private static Handle replace(final Handle call, final Type[] captured) {
        final int tag = call.getTag();
        if (tag != Opcodes.H_INVOKESTATIC && tag != Opcodes.H_INVOKEVIRTUAL && tag != Opcodes.H_INVOKEINTERFACE) {
            return call;
        }
        final String descriptor = replaced(tag == Opcodes.H_INVOKESTATIC, call.getOwner(), call.getName(), call.getDesc());
        if (descriptor == null || tag != Opcodes.H_INVOKESTATIC && captured.length != 0 && !captured[0].equals(Type.getArgumentTypes(descriptor)[0])) {
            return call;
        }
        return new Handle(Opcodes.H_INVOKESTATIC, WAITS, call.getName(), descriptor, false);
    }
}
