package dev.rikka.tools.refine;

import com.android.build.api.instrumentation.ClassContext;
import com.android.build.api.instrumentation.ClassData;
import org.gradle.api.Project;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import javax.annotation.Nonnull;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RefineOptimizationTest {
    private static byte[] createMetadataClass(final String fromInternal, final String toInternal, final boolean deprecated) {
        final String metadataInternal = fromInternal + "$" + RefineProcessor.REFINE_METADATA_CLASS_NAME;
        final ClassWriter cw = new ClassWriter(0);
        cw.visit(
                Opcodes.V1_8,
                Opcodes.ACC_FINAL | Opcodes.ACC_PRIVATE | Opcodes.ACC_SUPER,
                metadataInternal,
                null,
                "java/lang/Object",
                null
        );
        final AnnotationVisitor desc = cw.visitAnnotation(Type.getDescriptor(RefineProcessor.Descriptor.class), false);
        desc.visit("from", Type.getObjectType(fromInternal));
        desc.visit("to", Type.getObjectType(toInternal));
        desc.visitEnd();
        if (!deprecated) {
            cw.visitAnnotation("L" + RefineProcessor.REFINE_NS_PACKAGE + "/" + toInternal + ";", false).visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] createCallerClass(final String className, final String targetInternal, final boolean includeLongAndDouble) {
        final ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, className, null, "java/lang/Object", null);

        cw.visitField(Opcodes.ACC_PRIVATE, "ref", "L" + targetInternal + ";", null, null).visitEnd();

        final MethodVisitor mv = cw.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "call",
                "(Ljava/lang/Object;)L" + targetInternal + ";",
                null,
                null
        );
        mv.visitCode();
        if (includeLongAndDouble) {
            mv.visitLdcInsn(123456789012345L);
            mv.visitInsn(Opcodes.POP2);
            mv.visitLdcInsn(3.141592653589793);
            mv.visitInsn(Opcodes.POP2);
        }
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitTypeInsn(Opcodes.CHECKCAST, targetInternal);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] createUntouchedClass(final String className) {
        final ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, className, null, "java/lang/Object", null);
        final MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "compute", "(JJ)D", null, null);
        mv.visitCode();
        mv.visitLdcInsn(987654321012345L);
        mv.visitVarInsn(Opcodes.LLOAD, 0);
        mv.visitInsn(Opcodes.LADD);
        mv.visitInsn(Opcodes.L2D);
        mv.visitLdcInsn(2.718281828459045);
        mv.visitInsn(Opcodes.DADD);
        mv.visitInsn(Opcodes.DRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    void constantPoolMatcherDetectsAndSkipsAccurately() {
        final ConstantPoolMatcher matcher = ConstantPoolMatcher.compile(Arrays.asList(
                "android/content/res/AssetManagerHidden",
                "android/content/res/ResourcesHidden"
        ));

        final byte[] callerBytes = createCallerClass("com/example/Caller", "android/content/res/AssetManagerHidden", true);
        final byte[] untouchedBytes = createUntouchedClass("com/example/Plain");

        assertTrue(matcher.mayReferenceAny(callerBytes));
        assertFalse(matcher.mayReferenceAny(untouchedBytes));
        assertFalse(matcher.mayReferenceAny(new byte[]{1, 2, 3, 4}));
    }

    @Test
    void constantPoolMatcherHandlesManyPatternsAndFallbackOnUnknownTag() {
        final List<String> many = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            many.add("android/internal/StubClass" + i + "Hidden");
        }
        final ConstantPoolMatcher matcher = ConstantPoolMatcher.compile(many);

        assertTrue(matcher.mayReferenceAny(createCallerClass("com/example/Hit", "android/internal/StubClass299Hidden", true)));
        assertFalse(matcher.mayReferenceAny(createUntouchedClass("com/example/Miss")));

        // Unknown constant pool tag (e.g., 99) must conservatively return true.
        final byte[] unknownTag = new byte[]{
                (byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE,
                0, 0, 0, 65,
                0, 2, // cp_count = 2 -> 1 entry
                99    // unknown tag
        };
        assertTrue(matcher.mayReferenceAny(unknownTag));
    }

    @Test
    void metadataScannerReadsJarsAndDirsAndDetectsDeprecated(@TempDir final Path tempDir) throws IOException {
        final File jarFile = tempDir.resolve("stubs.jar").toFile();
        try (final ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(jarFile))) {
            zos.putNextEntry(new ZipEntry("android/content/res/AssetManagerHidden.class"));
            zos.write(createUntouchedClass("android/content/res/AssetManagerHidden"));
            zos.closeEntry();

            final String metaName = "android/content/res/AssetManagerHidden$" + RefineProcessor.REFINE_METADATA_CLASS_NAME + ".class";
            zos.putNextEntry(new ZipEntry(metaName));
            zos.write(createMetadataClass("android/content/res/AssetManagerHidden", "android/content/res/AssetManager", false));
            zos.closeEntry();
        }

        final Path dirRoot = tempDir.resolve("dir-stubs");
        final Path dirMeta = dirRoot.resolve("android/content/res/ResourcesHidden$" + RefineProcessor.REFINE_METADATA_CLASS_NAME + ".class");
        Files.createDirectories(dirMeta.getParent());
        Files.write(dirMeta, createMetadataClass("android/content/res/ResourcesHidden", "android/content/res/Resources", false));

        final Map<String, String> scanned = RefineMetadataScanner.scan(Arrays.asList(jarFile, dirRoot.toFile()));
        assertEquals(2, scanned.size());
        assertEquals("android/content/res/AssetManager", scanned.get("android/content/res/AssetManagerHidden"));
        assertEquals("android/content/res/Resources", scanned.get("android/content/res/ResourcesHidden"));

        final File mappingsFile = tempDir.resolve("mappings.txt").toFile();
        RefineMetadataScanner.writeMappings(mappingsFile, scanned);
        assertEquals(scanned, RefineMetadataScanner.readMappings(mappingsFile));

        // Deprecated metadata throws UnsupportedOperationException
        final Path deprecatedDir = tempDir.resolve("deprecated");
        final Path depMeta = deprecatedDir.resolve("com/foo/OldHidden$" + RefineProcessor.REFINE_METADATA_CLASS_NAME + ".class");
        Files.createDirectories(depMeta.getParent());
        Files.write(depMeta, createMetadataClass("com/foo/OldHidden", "com/foo/Old", true));
        assertThrows(UnsupportedOperationException.class, () ->
                RefineMetadataScanner.scan(Collections.singletonList(deprecatedDir.toFile()))
        );
    }

    @Test
    void remapperTransformsCleanlyAndPreservesDollarInnerNameWorkaround() {
        final Map<String, String> map = new HashMap<>();
        map.put("android/content/res/AssetManagerHidden", "android/content/res/AssetManager");
        final RefineRemapper remapper = new RefineRemapper(map);

        final byte[] original = createCallerClass("com/example/Caller", "android/content/res/AssetManagerHidden", true);
        final byte[] transformed = RefineRemapper.transformClass(original, remapper);

        // Clean constant pool: no leftover reference to AssetManagerHidden.
        final ConstantPoolMatcher oldMatcher = ConstantPoolMatcher.compile(
                Collections.singletonList("android/content/res/AssetManagerHidden")
        );
        final ConstantPoolMatcher newMatcher = ConstantPoolMatcher.compile(
                Collections.singletonList("android/content/res/AssetManager")
        );
        assertFalse(oldMatcher.mayReferenceAny(transformed));
        assertTrue(newMatcher.mayReferenceAny(transformed));

        // Verify descriptor was rewritten properly.
        final List<String> methodDescs = new ArrayList<>();
        new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                methodDescs.add(descriptor);
                return null;
            }
        }, ClassReader.SKIP_CODE);
        assertEquals(Collections.singletonList("(Ljava/lang/Object;)Landroid/content/res/AssetManager;"), methodDescs);

        // Verify $ inner-class workaround and null innerName safety
        assertEquals("$Inner", remapper.mapInnerClassName("a/b/Outer$$Inner", "a/b/Outer", "$Inner"));
        assertEquals(null, remapper.mapInnerClassName("a/b/Outer$1", "a/b/Outer", null));
    }

    @Test
    void remapperFallbackCachesNegativeAndPositiveLookups() {
        final AtomicInteger lookupCalls = new AtomicInteger();
        final ClassContext mockContext = new ClassContext() {
            @Nonnull
            @Override
            public ClassData getCurrentClassData() {
                throw new UnsupportedOperationException();
            }

            @Override
            public ClassData loadClassData(@Nonnull final String className) {
                lookupCalls.incrementAndGet();
                return null;
            }
        };

        final ConcurrentHashMap<String, String> cache = new ConcurrentHashMap<>();
        final RefineRemapper r1 = new RefineRemapper(mockContext, cache);
        final RefineRemapper r2 = new RefineRemapper(mockContext, cache);

        for (int i = 0; i < 100; i++) {
            assertEquals("java/lang/Object", r1.map("java/lang/Object"));
            assertEquals("java/lang/Object", r2.map("java/lang/Object"));
        }
        assertEquals(1, lookupCalls.get(), "Negative lookup should be cached across remapper instances");
    }

    @Test
    void refineClassesTaskParallelDeterminismAndFastSkip(@TempDir final Path tempDir) throws IOException {
        // Prepare compileOnly stubs jar with metadata
        final File stubsJar = tempDir.resolve("stubs.jar").toFile();
        try (final ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(stubsJar))) {
            final String metaName = "android/content/res/AssetManagerHidden$" + RefineProcessor.REFINE_METADATA_CLASS_NAME + ".class";
            zos.putNextEntry(new ZipEntry(metaName));
            zos.write(createMetadataClass("android/content/res/AssetManagerHidden", "android/content/res/AssetManager", false));
            zos.closeEntry();
        }

        // Prepare input dir with > 64 classes to exercise parallel pipeline + 1 caller + 1 excluded caller + resource
        final Path classesDir = tempDir.resolve("classes");
        final byte[] callerBytes = createCallerClass("com/example/Caller", "android/content/res/AssetManagerHidden", true);
        final byte[] excludedCallerBytes = createCallerClass("com/excluded/IgnoredCaller", "android/content/res/AssetManagerHidden", false);
        final byte[] plainBytes = createUntouchedClass("com/example/Plain0");

        writeFile(classesDir.resolve("com/example/Caller.class"), callerBytes);
        writeFile(classesDir.resolve("com/excluded/IgnoredCaller.class"), excludedCallerBytes);
        writeFile(classesDir.resolve("META-INF/sample.kotlin_module"), new byte[]{1, 2, 3});
        for (int i = 0; i < 100; i++) {
            writeFile(classesDir.resolve("com/example/Plain" + i + ".class"),
                    i == 0 ? plainBytes : createUntouchedClass("com/example/Plain" + i));
        }

        final File out1 = tempDir.resolve("out1.jar").toFile();
        final File out2 = tempDir.resolve("out2.jar").toFile();

        runRefineTask(tempDir, stubsJar, classesDir, out1);
        runRefineTask(tempDir, stubsJar, classesDir, out2);

        // Deterministic byte-for-byte identical JAR across runs
        assertArrayEquals(Files.readAllBytes(out1.toPath()), Files.readAllBytes(out2.toPath()));

        final ConstantPoolMatcher oldMatcher = ConstantPoolMatcher.compile(
                Collections.singletonList("android/content/res/AssetManagerHidden")
        );
        final ConstantPoolMatcher newMatcher = ConstantPoolMatcher.compile(
                Collections.singletonList("android/content/res/AssetManager")
        );

        try (final ZipFile zip = new ZipFile(out1)) {
            final ZipEntry callerEntry = zip.getEntry("com/example/Caller.class");
            assertEquals(ZipEntry.STORED, callerEntry.getMethod());
            final byte[] outCaller = zip.getInputStream(callerEntry).readAllBytes();
            assertFalse(oldMatcher.mayReferenceAny(outCaller));
            assertTrue(newMatcher.mayReferenceAny(outCaller));

            // Excluded caller untouched
            final byte[] outExcluded = zip.getInputStream(zip.getEntry("com/excluded/IgnoredCaller.class")).readAllBytes();
            assertArrayEquals(excludedCallerBytes, outExcluded);

            // Untouched plain class copied byte-for-byte verbatim (never touched by ASM)
            final byte[] outPlain = zip.getInputStream(zip.getEntry("com/example/Plain0.class")).readAllBytes();
            assertArrayEquals(plainBytes, outPlain);

            // Non-class resource preserved
            assertArrayEquals(new byte[]{1, 2, 3}, zip.getInputStream(zip.getEntry("META-INF/sample.kotlin_module")).readAllBytes());
        }
    }

    private static void runRefineTask(final Path tempDir, final File stubsJar, final Path classesDir, final File outputJar) throws IOException {
        final Project project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
        final RefineClassesTask task = project.getTasks().create("refineTest_" + outputJar.getName(), RefineClassesTask.class);
        task.getCompileClasspath().from(stubsJar);
        task.getInputDirs().add(project.getLayout().getProjectDirectory().dir(classesDir.toAbsolutePath().toString()));
        task.getExcludes().add("com/excluded/**");
        task.getOutputJar().set(outputJar);
        task.execute();
    }

    private static void writeFile(final Path path, final byte[] bytes) throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, bytes);
    }
}
