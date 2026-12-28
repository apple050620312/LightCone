package lightcone.cpu;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** 綁定核心之後，讓外掛問到的處理器數仍是整個伺服器的，否則在區域執行緒上建立的執行緒池會太小。 */
public final class ProcessorCalls {

    private static final String OWNER = "java/lang/Runtime";
    private static final String NAME = "availableProcessors";

    private ProcessorCalls() {}

    /** 載入外掛的類別時呼叫。沒有綁定核心，或沒有用到時原樣回傳。 */
    public static byte[] rewrite(final byte[] bytecode) {
        return CpuAffinity.isUsed() ? redirect(bytecode) : bytecode;
    }

    static byte[] redirect(final byte[] bytecode) {
        final ClassReader reader = new ClassReader(bytecode);
        final ClassWriter writer = new ClassWriter(reader, 0);
        final boolean[] changed = new boolean[1];
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(final int access, final String name, final String descriptor, final String signature, final String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9, super.visitMethod(access, name, descriptor, signature, exceptions)) {
                    @Override
                    public void visitMethodInsn(final int opcode, final String owner, final String name, final String descriptor, final boolean isInterface) {
                        if (opcode == Opcodes.INVOKEVIRTUAL && owner.equals(OWNER) && name.equals(NAME)) {
                            changed[0] = true;
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, "lightcone/cpu/CpuAffinity", NAME, "(Ljava/lang/Runtime;)I", false);
                        } else {
                            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                        }
                    }
                };
            }
        }, 0);
        return changed[0] ? writer.toByteArray() : bytecode;
    }
}
