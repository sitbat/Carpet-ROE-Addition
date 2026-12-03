import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.constant.ConstantDescs;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/** Test-only agent for deterministic collision and native copy-warning directions. */
public final class FreezeOrgBackupClock {
    private static final long COLLISION = 1_760_000_000_000L;

    public static void premain(String mode, Instrumentation instrumentation) {
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] bytes) {
                if (!"boat/carpetorgaddition/util/IOUtils".equals(name)) {
                    return null;
                }
                var api = ClassFile.of();
                var clock = api.transformClass(api.parse(bytes), ClassTransform.transformingMethods(
                        method -> method.methodName().stringValue().startsWith("backupFile"),
                        MethodTransform.transformingCode((code, element) -> {
                            if (element instanceof InvokeInstruction call && call.opcode() == Opcode.INVOKESTATIC
                                    && call.owner().asInternalName().equals("java/lang/System")
                                    && call.name().equalsString("currentTimeMillis")) {
                                code.ldc(COLLISION);
                            } else {
                                code.with(element);
                            }
                        })));
                if (!"copy-close".equals(mode)) {
                    return clock;
                }
                var ioException = ClassDesc.of("java.io.IOException");
                return api.transformClass(api.parse(clock), ClassTransform.transformingMethods(
                        method -> method.methodName().stringValue().startsWith("copyFile"),
                        MethodTransform.transformingCode((code, element) -> {
                            code.with(element);
                            if (element instanceof InvokeInstruction call && call.opcode() == Opcode.INVOKEVIRTUAL
                                    && call.owner().asInternalName().equals("java/io/BufferedOutputStream")
                                    && call.name().equalsString("close")) {
                                code.new_(ioException).dup().ldc("fixture copy close failure after flush")
                                        .invokespecial(ioException, "<init>",
                                                MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String))
                                        .athrow();
                            }
                        })));
            }
        });
    }
}
