package dev.rikka.tools.refine;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Discovers {@code @RefineAs} metadata classes ({@code *$<REFINE_METADATA_CLASS_NAME>.class})
 * across classpath JARs and directories by scanning ZIP central directories / file names only,
 * reading only the matching metadata classes.
 */
final class RefineMetadataScanner {
    static final String METADATA_CLASS_SUFFIX = "$" + RefineProcessor.REFINE_METADATA_CLASS_NAME + ".class";
    private static final String DESCRIPTOR_ANNOTATION =
            "L" + RefineProcessor.Descriptor.class.getName().replace('.', '/') + ";";
    private static final String REFINE_NS_PREFIX = "L" + RefineProcessor.REFINE_NS_PACKAGE + "/";

    private RefineMetadataScanner() {
    }

    /**
     * Scans all provided JARs and directories for HiddenApiRefine metadata classes and returns
     * an unmodifiable, deterministically sorted map from source internal class name to target
     * internal class name (e.g. {@code android/content/res/AssetManagerHidden -> android/content/res/AssetManager}).
     */
    static Map<String, String> scan(final Collection<File> classpathEntries) throws IOException {
        if (classpathEntries == null || classpathEntries.isEmpty()) {
            return Collections.emptyMap();
        }

        final List<File> existing = new ArrayList<>(classpathEntries.size());
        for (final File file : classpathEntries) {
            if (file != null && file.exists()) {
                existing.add(file);
            }
        }
        if (existing.isEmpty()) {
            return Collections.emptyMap();
        }

        final Map<String, String> mappings;
        if (existing.size() > 8) {
            final ConcurrentSkipListMap<String, String> concurrent = new ConcurrentSkipListMap<>();
            try {
                existing.parallelStream().forEach(entry -> {
                    try {
                        scanEntry(entry, concurrent);
                    } catch (final IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            } catch (final UncheckedIOException e) {
                throw e.getCause();
            }
            mappings = concurrent;
        } else {
            final TreeMap<String, String> sorted = new TreeMap<>();
            for (final File entry : existing) {
                scanEntry(entry, sorted);
            }
            mappings = sorted;
        }

        return mappings.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(mappings));
    }

    private static void scanEntry(final File entry, final Map<String, String> out) throws IOException {
        if (entry.isDirectory()) {
            scanDirectory(entry.toPath(), out);
        } else if (entry.isFile() && isZipArchive(entry.getName())) {
            scanJar(entry, out);
        }
    }

    private static boolean isZipArchive(final String name) {
        final int len = name.length();
        if (len < 4) {
            return false;
        }
        return name.regionMatches(true, len - 4, ".jar", 0, 4)
                || name.regionMatches(true, len - 4, ".zip", 0, 4);
    }

    private static void scanJar(final File jarFile, final Map<String, String> out) throws IOException {
        try (final ZipFile zip = new ZipFile(jarFile)) {
            final Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                final ZipEntry zipEntry = entries.nextElement();
                if (zipEntry.isDirectory()) {
                    continue;
                }
                final String name = zipEntry.getName();
                if (!name.endsWith(METADATA_CLASS_SUFFIX)) {
                    continue;
                }
                try (final InputStream is = zip.getInputStream(zipEntry)) {
                    parseMetadataClass(name, is, out);
                }
            }
        }
    }

    private static void scanDirectory(final Path root, final Map<String, String> out) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) throws IOException {
                final Path fileName = file.getFileName();
                if (fileName != null && fileName.toString().endsWith(METADATA_CLASS_SUFFIX)) {
                    final String relative = root.relativize(file).toString().replace('\\', '/');
                    try (final InputStream is = new FileInputStream(file.toFile())) {
                        parseMetadataClass(relative, is, out);
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static void parseMetadataClass(
            final String entryName,
            final InputStream inputStream,
            final Map<String, String> out
    ) throws IOException {
        final ClassReader reader = new ClassReader(inputStream);
        final MetadataAnnotationVisitor visitor = new MetadataAnnotationVisitor();
        reader.accept(visitor, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

        if (!visitor.hasDescriptor) {
            return;
        }

        final String fromInternal = entryName.substring(0, entryName.length() - METADATA_CLASS_SUFFIX.length());
        if (visitor.targetInternal == null) {
            throw new UnsupportedOperationException(
                    "Use deprecated refine class " + entryName.substring(0, entryName.length() - ".class".length()).replace('/', '.')
            );
        }

        out.put(fromInternal, visitor.targetInternal);
    }

    static void writeMappings(final File file, final Map<String, String> mappings) throws IOException {
        final File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw new IOException("Failed to create directory: " + parent);
        }

        final TreeMap<String, String> sorted = new TreeMap<>(mappings);
        try (final BufferedWriter writer = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)
        )) {
            for (final Map.Entry<String, String> entry : sorted.entrySet()) {
                writer.write(entry.getKey());
                writer.write('=');
                writer.write(entry.getValue());
                writer.write('\n');
            }
        }
    }

    static Map<String, String> readMappings(final File file) throws IOException {
        if (file == null || !file.isFile() || file.length() == 0L) {
            return Collections.emptyMap();
        }

        final Map<String, String> mappings = new LinkedHashMap<>();
        try (final BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)
        )) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    continue;
                }
                final int sep = line.indexOf('=');
                if (sep > 0 && sep + 1 < line.length()) {
                    mappings.put(line.substring(0, sep), line.substring(sep + 1));
                }
            }
        }
        return mappings.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(mappings);
    }

    private static final class MetadataAnnotationVisitor extends ClassVisitor {
        boolean hasDescriptor;
        String targetInternal;

        MetadataAnnotationVisitor() {
            super(Opcodes.ASM9);
        }

        @Override
        public AnnotationVisitor visitAnnotation(final String descriptor, final boolean visible) {
            if (DESCRIPTOR_ANNOTATION.equals(descriptor)) {
                hasDescriptor = true;
            } else if (targetInternal == null
                    && descriptor.startsWith(REFINE_NS_PREFIX)
                    && descriptor.endsWith(";")
                    && descriptor.length() > REFINE_NS_PREFIX.length() + 1) {
                targetInternal = descriptor.substring(REFINE_NS_PREFIX.length(), descriptor.length() - 1);
            }
            return null;
        }
    }
}
