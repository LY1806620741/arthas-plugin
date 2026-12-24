package io.github.ly1806620741.arthas.plugin;

import java.io.ByteArrayOutputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;

import com.alibaba.deps.org.objectweb.asm.ClassReader;
import com.alibaba.deps.org.objectweb.asm.ClassVisitor;
import com.alibaba.deps.org.objectweb.asm.ClassWriter;
import com.alibaba.deps.org.objectweb.asm.FieldVisitor;
import com.alibaba.arthas.deps.org.slf4j.Logger;
import com.alibaba.arthas.deps.org.slf4j.LoggerFactory;
import com.alibaba.deps.org.objectweb.asm.Label;
import com.alibaba.deps.org.objectweb.asm.MethodVisitor;
import com.alibaba.deps.org.objectweb.asm.Opcodes;
import com.alibaba.deps.org.objectweb.asm.Type;
import com.alibaba.deps.org.objectweb.asm.commons.AdviceAdapter;


final class AsmMockEnhancer {

    private static final Type OBJECT_TYPE = Type.getType(Object.class);
    private static final Type OBJECT_ARRAY_TYPE = Type.getType(Object[].class);
    private static final Type THROWABLE_TYPE = Type.getType(Throwable.class);
    private static final Type CLASS_TYPE = Type.getType(Class.class);
    private static final Type STRING_TYPE = Type.getType(String.class);
    /**
     * 增强后的业务类只引用 bridge 包里这两个类（它们被追加到 bootstrap，任何加载器都看得见），
     * 不直接引用 Arthas 侧的 advice，因此业务侧不会被动看到 Arthas 的实现类及其依赖。
     */
    private static final Type BRIDGE_TYPE = Type.getObjectType("io/github/ly1806620741/arthas/bridge/MockBridge");
    private static final Type COMPLETION_TYPE = Type.getObjectType("io/github/ly1806620741/arthas/bridge/MockResult");
    private static final Type ADVICE_TYPE = BRIDGE_TYPE;

    private static final com.alibaba.deps.org.objectweb.asm.commons.Method ADVICE_INVOKE_METHOD =
            new com.alibaba.deps.org.objectweb.asm.commons.Method(
                    "invoke",
                    OBJECT_TYPE,
                    new Type[] { OBJECT_TYPE, CLASS_TYPE, STRING_TYPE, OBJECT_ARRAY_TYPE, Type.BOOLEAN_TYPE });
    private static final com.alibaba.deps.org.objectweb.asm.commons.Method ADVICE_IS_SKIPPED_METHOD =
            new com.alibaba.deps.org.objectweb.asm.commons.Method("isSkipped", Type.BOOLEAN_TYPE,
                    new Type[] { OBJECT_TYPE });
    private static final com.alibaba.deps.org.objectweb.asm.commons.Method ADVICE_COMPLETE_METHOD =
            new com.alibaba.deps.org.objectweb.asm.commons.Method("complete", COMPLETION_TYPE,
                    new Type[] { OBJECT_TYPE, CLASS_TYPE, OBJECT_TYPE, THROWABLE_TYPE });
    private static final com.alibaba.deps.org.objectweb.asm.commons.Method GET_RETURN_VALUE_METHOD =
            new com.alibaba.deps.org.objectweb.asm.commons.Method("getValue", OBJECT_TYPE, new Type[0]);
    private static final com.alibaba.deps.org.objectweb.asm.commons.Method GET_THROWABLE_METHOD =
            new com.alibaba.deps.org.objectweb.asm.commons.Method("getThrowable", THROWABLE_TYPE, new Type[0]);
    private static final com.alibaba.deps.org.objectweb.asm.commons.Method GET_THROW_EXP_METHOD =
            new com.alibaba.deps.org.objectweb.asm.commons.Method("getThrowExp", THROWABLE_TYPE,
                    new Type[] { OBJECT_TYPE });

    private static final Logger logger = LoggerFactory.getLogger(AsmMockEnhancer.class);

    private AsmMockEnhancer() {
    }

    static byte[] enhance(Instrumentation instrumentation, Class<?> clazz, Set<String> mockedMethodNames)
            throws IOException {
        if (mockedMethodNames.isEmpty()) {
            throw new IllegalArgumentException("No method matched for class: " + clazz.getName());
        }
        byte[] originalBytes = readClassBytes(clazz);
        ClassReader classReader = new ClassReader(originalBytes);
        ClassWriter classWriter = new LoaderAwareClassWriter(classReader,
                ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS, clazz.getClassLoader());
        MockClassVisitor visitor = new MockClassVisitor(classWriter, mockedMethodNames);
        // JaCoCo 之类 agent 会在类里加字段（$jacocoData）。重定义时字段集合必须和"当前生效的定义"一致，
        // 否则 JVMTI 直接拒绝：attempted to change the schema (add/remove fields)。
        visitor.setExtraFields(collectAddedFields(originalBytes, captureLiveBytes(instrumentation, clazz)));
        classReader.accept(visitor, ClassReader.EXPAND_FRAMES);
        return classWriter.toByteArray();
    }

    /** 一个字段的"原样照抄"信息：access / name / descriptor / signature / constant value。 */
    static final class FieldSpec {
        final int access;
        final String name;
        final String descriptor;
        final String signature;
        final Object value;

        FieldSpec(int access, String name, String descriptor, String signature, Object value) {
            this.access = access;
            this.name = name;
            this.descriptor = descriptor;
            this.signature = signature;
            this.value = value;
        }
    }

    /**
     * 拿"当前真正生效"的字节：用一个只观察不改写的 transformer 触发一次 retransform。
     * JaCoCo 的 transformer 不是 retransformable 的，所以拿到的是已经插桩过的那份定义。
     */
    private static byte[] captureLiveBytes(Instrumentation instrumentation, Class<?> clazz) {
        if (instrumentation == null || !instrumentation.isModifiableClass(clazz)) {
            return null;
        }
        final byte[][] holder = new byte[1][];
        ClassFileTransformer capture = new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                    java.security.ProtectionDomain protectionDomain, byte[] classfileBuffer) {
                if (classBeingRedefined == clazz && classfileBuffer != null) {
                    holder[0] = classfileBuffer;
                }
                return null;
            }
        };
        instrumentation.addTransformer(capture, true);
        try {
            instrumentation.retransformClasses(clazz);
        } catch (Throwable e) {
            logger.debug("Failed to capture live bytes of {}: {}", clazz.getName(), e.toString());
        } finally {
            instrumentation.removeTransformer(capture);
        }
        return holder[0];
    }

    /** live 里有、但干净字节里没有的字段（就是 agent 注入的那些），照原样抄回去。 */
    static List<FieldSpec> collectAddedFields(byte[] originalBytes, byte[] liveBytes) {
        if (liveBytes == null) {
            return java.util.Collections.emptyList();
        }
        Set<String> existing = new HashSet<>();
        for (FieldSpec spec : readFields(originalBytes)) {
            existing.add(spec.name);
        }
        List<FieldSpec> added = new ArrayList<>();
        for (FieldSpec spec : readFields(liveBytes)) {
            if (!existing.contains(spec.name)) {
                added.add(spec);
            }
        }
        return added;
    }

    private static List<FieldSpec> readFields(byte[] bytes) {
        final List<FieldSpec> fields = new ArrayList<>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                fields.add(new FieldSpec(access, name, descriptor, signature, value));
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return fields;
    }

    private static byte[] readClassBytes(Class<?> clazz) throws IOException {
        String resourceName = clazz.getName().replace('.', '/') + ".class";
        ClassLoader classLoader = clazz.getClassLoader();
        InputStream inputStream = classLoader != null
                ? classLoader.getResourceAsStream(resourceName)
                : ClassLoader.getSystemResourceAsStream(resourceName);
        if (inputStream == null) {
            throw new IOException("Unable to locate original class bytes for " + clazz.getName());
        }
        try (InputStream in = inputStream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static final class MockClassVisitor extends ClassVisitor {

        private final Set<String> mockedMethodNames;
        private String classInternalName;
        private List<FieldSpec> extraFields = java.util.Collections.emptyList();

        void setExtraFields(List<FieldSpec> extraFields) {
            this.extraFields = extraFields == null ? java.util.Collections.emptyList() : extraFields;
        }

        @Override
        public void visitEnd() {
            for (FieldSpec spec : extraFields) {
                FieldVisitor fieldVisitor = super.visitField(spec.access, spec.name, spec.descriptor,
                        spec.signature, spec.value);
                if (fieldVisitor != null) {
                    fieldVisitor.visitEnd();
                }
            }
            super.visitEnd();
        }

        private MockClassVisitor(ClassVisitor classVisitor, Set<String> mockedMethodNames) {
            super(Opcodes.ASM9, classVisitor);
            this.mockedMethodNames = mockedMethodNames;
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
            this.classInternalName = name;
            super.visit(version, access, name, signature, superName, interfaces);
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                String[] exceptions) {
            MethodVisitor methodVisitor = super.visitMethod(access, name, descriptor, signature, exceptions);
            if (shouldEnhance(access, name)) {
                return new MockMethodVisitor(methodVisitor, access, name, descriptor,
                        Type.getObjectType(classInternalName));
            }
            return methodVisitor;
        }

        private boolean shouldEnhance(int access, String name) {
            return mockedMethodNames.contains(name)
                    && !"<init>".equals(name)
                    && !"<clinit>".equals(name)
                    && (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0;
        }
    }

    private static final class MockMethodVisitor extends AdviceAdapter {

        private final Type ownerType;
        private final String methodName;
        private final Type returnType;
        private final Type[] argumentTypes;
        private final Label tryStart = new Label();
        private final Label tryEnd = new Label();
        private final Label catchHandler = new Label();

        private int argsArrayLocal;
        private int contextLocal;
        private int completionLocal;
        private boolean tryBlockStarted;

        private MockMethodVisitor(MethodVisitor methodVisitor, int access, String name, String descriptor,
                Type ownerType) {
            super(Opcodes.ASM9, methodVisitor, access, name, descriptor);
            this.ownerType = ownerType;
            this.methodName = name;
            this.returnType = Type.getReturnType(descriptor);
            this.argumentTypes = Type.getArgumentTypes(descriptor);
        }

        @Override
        protected void onMethodEnter() {
            argsArrayLocal = newLocal(OBJECT_ARRAY_TYPE);
            contextLocal = newLocal(OBJECT_TYPE);
            completionLocal = newLocal(COMPLETION_TYPE);

            push(argumentTypes.length);
            newArray(OBJECT_TYPE);
            storeLocal(argsArrayLocal);

            for (int i = 0; i < argumentTypes.length; i++) {
                loadLocal(argsArrayLocal);
                push(i);
                loadArg(i);
                boxIfNeeded(argumentTypes[i]);
                arrayStore(OBJECT_TYPE);
            }

            if ((methodAccess & Opcodes.ACC_STATIC) != 0) {
                visitInsn(Opcodes.ACONST_NULL);
            } else {
                loadThis();
            }
            push(ownerType);
            push(methodName);
            loadLocal(argsArrayLocal);
            push(false);
            invokeStatic(ADVICE_TYPE, ADVICE_INVOKE_METHOD);
            storeLocal(contextLocal);

            Label continueLabel = newLabel();
            loadLocal(contextLocal);
            ifNull(continueLabel);

            // mock -e：advice 已把待抛异常放进 OgnlContext.throwExp，直接抛出并跳过方法体
            Label noThrowExpLabel = newLabel();
            loadLocal(contextLocal);
            invokeStatic(BRIDGE_TYPE, GET_THROW_EXP_METHOD);
            ifNull(noThrowExpLabel);
            loadLocal(contextLocal);
            invokeStatic(BRIDGE_TYPE, GET_THROW_EXP_METHOD);
            throwException();
            mark(noThrowExpLabel);

            for (int i = 0; i < argumentTypes.length; i++) {
                loadLocal(argsArrayLocal);
                push(i);
                arrayLoad(OBJECT_TYPE);
                castOrUnbox(argumentTypes[i]);
                storeArg(i);
            }

            loadLocal(contextLocal);
            invokeStatic(ADVICE_TYPE, ADVICE_IS_SKIPPED_METHOD);
            ifZCmp(EQ, continueLabel);

            invokeCompleteWithDefaultReturn();
            emitTerminalExit();

            mark(continueLabel);
            mark(tryStart);
            tryBlockStarted = true;
        }

        @Override
        protected void onMethodExit(int opcode) {
            if (opcode == ATHROW) {
                return;
            }

            int returnedObjectLocal = newLocal(OBJECT_TYPE);
            int thrownLocal = newLocal(THROWABLE_TYPE);
            if (Type.VOID_TYPE.equals(returnType)) {
                visitInsn(Opcodes.ACONST_NULL);
                storeLocal(returnedObjectLocal);
            } else {
                int originalReturnLocal = newLocal(returnType);
                storeLocal(originalReturnLocal);
                loadLocal(originalReturnLocal);
                boxIfNeeded(returnType);
                storeLocal(returnedObjectLocal);
            }

            visitInsn(Opcodes.ACONST_NULL);
            storeLocal(thrownLocal);
            invokeComplete(returnedObjectLocal, thrownLocal);
            emitCompletionThrowableCheck();

            if (!Type.VOID_TYPE.equals(returnType)) {
                loadLocal(completionLocal);
                invokeVirtual(COMPLETION_TYPE, GET_RETURN_VALUE_METHOD);
                castOrUnbox(returnType);
            }
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            if (tryBlockStarted) {
                mark(tryEnd);
                visitTryCatchBlock(tryStart, tryEnd, catchHandler, THROWABLE_TYPE.getInternalName());
                mark(catchHandler);
                int throwableLocal = newLocal(THROWABLE_TYPE);
                int returnedObjectLocal = newLocal(OBJECT_TYPE);
                storeLocal(throwableLocal);
                pushBoxedDefaultValue(returnType);
                storeLocal(returnedObjectLocal);
                invokeComplete(returnedObjectLocal, throwableLocal);
                emitTerminalExit();
            }
            super.visitMaxs(maxStack, maxLocals);
        }

        private void invokeCompleteWithDefaultReturn() {
            int returnedObjectLocal = newLocal(OBJECT_TYPE);
            int thrownLocal = newLocal(THROWABLE_TYPE);
            pushBoxedDefaultValue(returnType);
            storeLocal(returnedObjectLocal);
            visitInsn(Opcodes.ACONST_NULL);
            storeLocal(thrownLocal);
            invokeComplete(returnedObjectLocal, thrownLocal);
        }

        private void invokeComplete(int returnedObjectLocal, int thrownLocal) {
            loadLocal(contextLocal);
            push(ownerType);
            loadLocal(returnedObjectLocal);
            loadLocal(thrownLocal);
            invokeStatic(ADVICE_TYPE, ADVICE_COMPLETE_METHOD);
            storeLocal(completionLocal);
        }

        private void emitCompletionThrowableCheck() {
            Label noThrowableLabel = newLabel();
            loadLocal(completionLocal);
            invokeVirtual(COMPLETION_TYPE, GET_THROWABLE_METHOD);
            ifNull(noThrowableLabel);
            loadLocal(completionLocal);
            invokeVirtual(COMPLETION_TYPE, GET_THROWABLE_METHOD);
            throwException();
            mark(noThrowableLabel);
        }

        private void emitTerminalExit() {
            emitCompletionThrowableCheck();
            if (Type.VOID_TYPE.equals(returnType)) {
                returnValue();
                return;
            }
            loadLocal(completionLocal);
            invokeVirtual(COMPLETION_TYPE, GET_RETURN_VALUE_METHOD);
            castOrUnbox(returnType);
            returnValue();
        }

        private void boxIfNeeded(Type type) {
            if (type.getSort() != Type.OBJECT && type.getSort() != Type.ARRAY) {
                box(type);
            }
        }

        private void castOrUnbox(Type type) {
            if (type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY) {
                checkCast(type);
                return;
            }
            unbox(type);
        }

        private void pushBoxedDefaultValue(Type type) {
            switch (type.getSort()) {
            case Type.VOID:
            case Type.OBJECT:
            case Type.ARRAY:
                visitInsn(Opcodes.ACONST_NULL);
                return;
            case Type.BOOLEAN:
            case Type.BYTE:
            case Type.CHAR:
            case Type.SHORT:
            case Type.INT:
                push(0);
                box(type);
                return;
            case Type.LONG:
                push(0L);
                box(type);
                return;
            case Type.FLOAT:
                push(0.0f);
                box(type);
                return;
            case Type.DOUBLE:
                push(0.0d);
                box(type);
                return;
            default:
                throw new IllegalStateException("Unsupported return type: " + type);
            }
        }
    }

    private static final class LoaderAwareClassWriter extends ClassWriter {

        private final TypeHierarchy hierarchy;

        private LoaderAwareClassWriter(ClassReader classReader, int flags, ClassLoader classLoader) {
            super(classReader, flags);
            this.hierarchy = new TypeHierarchy(classLoader);
        }

        @Override
        protected String getCommonSuperClass(String type1, String type2) {
            return hierarchy.commonSuperClass(type1, type2);
        }
    }

    /**
     * 只读 class 文件头解析继承关系，绝不在 transform 回调里调用 {@code Class.forName} 定义新类。
     *
     * <p>在 {@code ClassFileTransformer} 里加载类会重入 JVM 的定义过程：fat jar（Spring Boot 嵌套 jar
     * 加载器）下，attach 之后首次加载的 Jackson 类会因此抛 {@code VerifyError: Bad return type}。
     * 这里退化为"读字节码头"，只解析 superName / interfaces，不触发任何类初始化。</p>
     */
    private static final class TypeHierarchy {

        private final ClassLoader classLoader;
        private final Map<String, ClassHeader> headers = new HashMap<String, ClassHeader>();

        private TypeHierarchy(ClassLoader classLoader) {
            this.classLoader = classLoader;
        }

        private String commonSuperClass(String type1, String type2) {
            if (type1.equals(type2)) {
                return type1;
            }
            if (isArrayType(type1) || isArrayType(type2)) {
                return "java/lang/Object";
            }
            if (isAssignable(type1, type2)) {
                return type1;
            }
            if (isAssignable(type2, type1)) {
                return type2;
            }
            ClassHeader header1 = header(type1);
            ClassHeader header2 = header(type2);
            if (header1 == null || header2 == null || header1.isInterface || header2.isInterface) {
                return "java/lang/Object";
            }
            String current = header1.superName;
            while (current != null) {
                if (isAssignable(current, type2)) {
                    return current;
                }
                ClassHeader header = header(current);
                current = header == null ? null : header.superName;
            }
            return "java/lang/Object";
        }

        /** 判断 {@code superName}（内部名）是不是 {@code subName} 的父类型，纯字节码头遍历。 */
        private boolean isAssignable(String superName, String subName) {
            if (superName.equals(subName)) {
                return true;
            }
            Deque<String> queue = new ArrayDeque<String>();
            Set<String> visited = new HashSet<String>();
            queue.add(subName);
            while (!queue.isEmpty()) {
                String current = queue.poll();
                if (!visited.add(current)) {
                    continue;
                }
                if (superName.equals(current)) {
                    return true;
                }
                ClassHeader header = header(current);
                if (header == null) {
                    continue;
                }
                if (header.superName != null) {
                    queue.add(header.superName);
                }
                for (String interfaceName : header.interfaces) {
                    queue.add(interfaceName);
                }
            }
            return false;
        }

        private ClassHeader header(String internalName) {
            if (headers.containsKey(internalName)) {
                return headers.get(internalName);
            }
            ClassHeader header = readHeader(internalName);
            headers.put(internalName, header);
            return header;
        }

        private ClassHeader readHeader(String internalName) {
            InputStream inputStream = openClassFile(internalName);
            if (inputStream == null) {
                return null;
            }
            try (InputStream in = inputStream) {
                ClassReader reader = new ClassReader(in);
                return new ClassHeader(reader.getSuperName(), reader.getInterfaces(),
                        (reader.getAccess() & Opcodes.ACC_INTERFACE) != 0);
            } catch (IOException | RuntimeException e) {
                return null;
            }
        }

        private InputStream openClassFile(String internalName) {
            String resourceName = internalName + ".class";
            if (classLoader != null) {
                InputStream stream = classLoader.getResourceAsStream(resourceName);
                if (stream != null) {
                    return stream;
                }
            }
            return ClassLoader.getSystemResourceAsStream(resourceName);
        }

        private static boolean isArrayType(String internalName) {
            return internalName.startsWith("[");
        }
    }

    private static final class ClassHeader {

        private final String superName;
        private final String[] interfaces;
        private final boolean isInterface;

        private ClassHeader(String superName, String[] interfaces, boolean isInterface) {
            this.superName = superName;
            this.interfaces = interfaces == null ? new String[0] : interfaces;
            this.isInterface = isInterface;
        }
    }
}



