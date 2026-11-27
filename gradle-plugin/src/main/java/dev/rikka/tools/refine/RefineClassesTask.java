package dev.rikka.tools.refine;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.Directory;
import org.gradle.api.file.RegularFile;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.SetProperty;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Fast parallel {@code ScopedArtifacts.Scope.PROJECT} transform task that:
 * <ol>
 *   <li>Scans classpath JARs/dirs for {@code *$<REFINE_METADATA_CLASS_NAME>.class} entries only.</li>
 *   <li>Pre-filters every {@code .class} file with a zero-allocation constant-pool UTF-8 matcher,
 *       skipping ASM completely for untouched classes (~99.8% of classes).</li>
 *   <li>Remaps only matching classes with ASM {@link RefineRemapper}.</li>
 *   <li>Computes CRC32 in parallel and writes a deterministic, uncompressed ({@code STORED}) JAR.</li>
 * </ol>
 */
@CacheableTask
public abstract class RefineClassesTask extends DefaultTask {
    private static final int PARALLEL_THRESHOLD = 64;
    private static final int MAX_WORKERS = 16;
    private static final int IO_BUFFER_SIZE = 256 * 1024;

    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ListProperty<RegularFile> getInputJars();

    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ListProperty<Directory> getInputDirs();

    @Classpath
    public abstract ConfigurableFileCollection getCompileClasspath();

    @Input
    @Optional
    public abstract SetProperty<String> getExcludes();

    @OutputFile
    public abstract RegularFileProperty getOutputJar();

    @TaskAction
    public void execute() throws IOException {
        final List<ZipFile> openInputZips = new ArrayList<>();
        try {
            final Map<String, String> mappings = new HashMap<>(
                    RefineMetadataScanner.scan(getCompileClasspath().getFiles())
            );

            final TreeMap<String, InputSource> entries = collectInputs(openInputZips, mappings);
            final Map<String, String> immutableMappings = mappings.isEmpty()
                    ? Collections.emptyMap()
                    : Collections.unmodifiableMap(mappings);

            final ConstantPoolMatcher matcher = immutableMappings.isEmpty()
                    ? null
                    : ConstantPoolMatcher.compile(immutableMappings.keySet());
            final RefineRemapper remapper = immutableMappings.isEmpty()
                    ? null
                    : new RefineRemapper(immutableMappings);
            final List<PathMatcher> excludeMatchers = compileExcludes(getExcludes().getOrElse(Collections.emptySet()));

            final File outputFile = getOutputJar().get().getAsFile();
            final File parent = outputFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
                throw new IOException("Failed to create output directory: " + parent);
            }

            writeOutputJar(outputFile, entries, matcher, remapper, excludeMatchers);
        } finally {
            for (final ZipFile zip : openInputZips) {
                try {
                    zip.close();
                } catch (final IOException ignored) {
                }
            }
        }
    }

    private TreeMap<String, InputSource> collectInputs(
            final List<ZipFile> openInputZips,
            final Map<String, String> mappings
    ) throws IOException {
        final TreeMap<String, InputSource> entries = new TreeMap<>();

        for (final Directory dir : getInputDirs().get()) {
            final Path root = dir.getAsFile().toPath();
            if (!Files.isDirectory(root)) {
                continue;
            }
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) throws IOException {
                    final String relative = normalizePath(root.relativize(file).toString());
                    if (relative.isEmpty()) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (relative.endsWith(RefineMetadataScanner.METADATA_CLASS_SUFFIX)) {
                        try (final InputStream is = new FileInputStream(file.toFile())) {
                            RefineMetadataScanner.parseMetadataClass(relative, is, mappings);
                        }
                    }
                    entries.putIfAbsent(relative, new FileInputSource(file));
                    return FileVisitResult.CONTINUE;
                }
            });
        }

        for (final RegularFile jar : getInputJars().get()) {
            final File jarFile = jar.getAsFile();
            if (!jarFile.isFile()) {
                continue;
            }
            final ZipFile zip = new ZipFile(jarFile);
            openInputZips.add(zip);
            final Enumeration<? extends ZipEntry> zipEntries = zip.entries();
            while (zipEntries.hasMoreElements()) {
                final ZipEntry zipEntry = zipEntries.nextElement();
                if (zipEntry.isDirectory()) {
                    continue;
                }
                final String name = normalizePath(zipEntry.getName());
                if (name.isEmpty()) {
                    continue;
                }
                if (name.endsWith(RefineMetadataScanner.METADATA_CLASS_SUFFIX)) {
                    try (final InputStream is = zip.getInputStream(zipEntry)) {
                        RefineMetadataScanner.parseMetadataClass(name, is, mappings);
                    }
                }
                entries.putIfAbsent(name, new ZipInputSource(zip, zipEntry));
            }
        }

        return entries;
    }

    private static void writeOutputJar(
            final File outputFile,
            final TreeMap<String, InputSource> entries,
            final ConstantPoolMatcher matcher,
            final RefineRemapper remapper,
            final List<PathMatcher> excludeMatchers
    ) throws IOException {
        try (final ZipOutputStream zos = new ZipOutputStream(
                new BufferedOutputStream(new FileOutputStream(outputFile), IO_BUFFER_SIZE)
        )) {
            if (entries.isEmpty()) {
                return;
            }

            final int count = entries.size();
            final int workers = count > PARALLEL_THRESHOLD
                    ? Math.min(Runtime.getRuntime().availableProcessors(), MAX_WORKERS)
                    : 1;

            if (workers <= 1) {
                for (final Map.Entry<String, InputSource> e : entries.entrySet()) {
                    final ProcessedEntry processed = processEntry(
                            e.getKey(),
                            e.getValue(),
                            matcher,
                            remapper,
                            excludeMatchers
                    );
                    writeStoredEntry(zos, processed);
                }
                return;
            }

            final AtomicInteger threadId = new AtomicInteger(1);
            final ExecutorService executor = Executors.newFixedThreadPool(workers, r -> {
                final Thread t = new Thread(r, "refine-classes-" + threadId.getAndIncrement());
                t.setDaemon(true);
                return t;
            });

            final int maxInFlight = workers * 8;
            final ArrayDeque<Future<ProcessedEntry>> inFlight = new ArrayDeque<>(maxInFlight);
            try {
                for (final Map.Entry<String, InputSource> e : entries.entrySet()) {
                    final String name = e.getKey();
                    final InputSource source = e.getValue();
                    inFlight.addLast(executor.submit(() ->
                            processEntry(name, source, matcher, remapper, excludeMatchers)
                    ));
                    if (inFlight.size() >= maxInFlight) {
                        writeStoredEntry(zos, awaitEntry(inFlight.removeFirst()));
                    }
                }
                while (!inFlight.isEmpty()) {
                    writeStoredEntry(zos, awaitEntry(inFlight.removeFirst()));
                }
            } finally {
                executor.shutdownNow();
            }
        }
    }

    private static ProcessedEntry awaitEntry(final Future<ProcessedEntry> future) throws IOException {
        try {
            return future.get();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while refining classes", e);
        } catch (final ExecutionException e) {
            final Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new RuntimeException("Failed while refining classes", cause);
        }
    }

    private static ProcessedEntry processEntry(
            final String name,
            final InputSource source,
            final ConstantPoolMatcher matcher,
            final RefineRemapper remapper,
            final List<PathMatcher> excludeMatchers
    ) throws IOException {
        byte[] bytes = source.readBytes();
        if (matcher != null
                && name.endsWith(".class")
                && !isExcluded(name, excludeMatchers)
                && matcher.mayReferenceAny(bytes)) {
            bytes = RefineRemapper.transformClass(bytes, remapper);
        }
        final CRC32 crc = new CRC32();
        crc.update(bytes);
        return new ProcessedEntry(name, bytes, crc.getValue());
    }

    private static void writeStoredEntry(final ZipOutputStream zos, final ProcessedEntry entry) throws IOException {
        final ZipEntry ze = new ZipEntry(entry.name);
        ze.setMethod(ZipEntry.STORED);
        ze.setTime(0L);
        ze.setSize(entry.bytes.length);
        ze.setCompressedSize(entry.bytes.length);
        ze.setCrc(entry.crc);
        zos.putNextEntry(ze);
        zos.write(entry.bytes);
        zos.closeEntry();
    }

    private static List<PathMatcher> compileExcludes(final Set<String> excludes) {
        if (excludes == null || excludes.isEmpty()) {
            return Collections.emptyList();
        }
        final FileSystem fs = FileSystems.getDefault();
        final List<PathMatcher> matchers = new ArrayList<>(excludes.size());
        for (final String pattern : excludes) {
            if (pattern == null || pattern.isEmpty()) {
                continue;
            }
            final String normalized = normalizePath(pattern);
            matchers.add(fs.getPathMatcher("glob:" + normalized));
        }
        return matchers;
    }

    private static boolean isExcluded(final String entryName, final List<PathMatcher> matchers) {
        if (matchers.isEmpty()) {
            return false;
        }
        final Path path = Paths.get(entryName);
        for (final PathMatcher matcher : matchers) {
            if (matcher.matches(path)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizePath(final String raw) {
        String normalized = raw.replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }

    private interface InputSource {
        byte[] readBytes() throws IOException;
    }

    private static final class FileInputSource implements InputSource {
        private final Path path;

        FileInputSource(final Path path) {
            this.path = path;
        }

        @Override
        public byte[] readBytes() throws IOException {
            return Files.readAllBytes(path);
        }
    }

    private static final class ZipInputSource implements InputSource {
        private final ZipFile zip;
        private final ZipEntry entry;

        ZipInputSource(final ZipFile zip, final ZipEntry entry) {
            this.zip = zip;
            this.entry = entry;
        }

        @Override
        public byte[] readBytes() throws IOException {
            try (final InputStream is = zip.getInputStream(entry)) {
                return is.readAllBytes();
            }
        }
    }

    private static final class ProcessedEntry {
        final String name;
        final byte[] bytes;
        final long crc;

        ProcessedEntry(final String name, final byte[] bytes, final long crc) {
            this.name = name;
            this.bytes = bytes;
            this.crc = crc;
        }
    }
}
