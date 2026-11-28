package dev.rikka.tools.refine;

import com.android.build.api.instrumentation.AsmClassVisitorFactory;
import com.android.build.api.instrumentation.ClassContext;
import com.android.build.api.instrumentation.ClassData;
import com.android.build.api.instrumentation.InstrumentationParameters;
import org.gradle.api.file.RegularFile;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.commons.ClassRemapper;

import javax.annotation.Nonnull;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AGP {@link AsmClassVisitorFactory} used in {@link RefineExtension.Scope#ALL} mode and for
 * host/unit test components in {@link RefineExtension.Scope#PROJECT} mode.
 *
 * <p>Must remain a pure Gradle managed type (no instance fields) so Gradle's Worker API
 * isolates and snapshots it cleanly without falling back to Java serialization.
 */
public abstract class RefineFactory implements AsmClassVisitorFactory<RefineFactory.Parameters> {
    public interface Parameters extends InstrumentationParameters {
        @InputFile
        @Optional
        @PathSensitive(PathSensitivity.NONE)
        RegularFileProperty getMappingsFile();
    }

    @Override
    @Nonnull
    public ClassVisitor createClassVisitor(
            final @Nonnull ClassContext classContext,
            final @Nonnull ClassVisitor classVisitor
    ) {
        final RegularFile regularFile = getParameters().get().getMappingsFile().getOrNull();
        final RefineRemapper remapper;
        if (regularFile != null) {
            final LoadedMappings loaded = MappingsCache.get(regularFile.getAsFile());
            if (loaded.mappings.isEmpty()) {
                return classVisitor;
            }
            remapper = loaded.remapper;
        } else {
            remapper = new RefineRemapper(classContext, MappingsCache.fallbackCacheFor(this));
        }
        return new ClassRemapper(getInstrumentationContext().getApiVersion().get(), classVisitor, remapper) {};
    }

    @Override
    public boolean isInstrumentable(final @Nonnull ClassData classData) {
        final RegularFile regularFile = getParameters().get().getMappingsFile().getOrNull();
        if (regularFile == null) {
            return true;
        }
        return !MappingsCache.get(regularFile.getAsFile()).mappings.isEmpty();
    }

    private static final class LoadedMappings {
        final long lastModified;
        final long length;
        final Map<String, String> mappings;
        final RefineRemapper remapper;

        LoadedMappings(final long lastModified, final long length, final Map<String, String> mappings) {
            this.lastModified = lastModified;
            this.length = length;
            this.mappings = mappings;
            this.remapper = mappings.isEmpty() ? null : new RefineRemapper(mappings);
        }
    }

    private static final class MappingsCache {
        private static final int MAX_ENTRIES = 64;
        private static final ConcurrentHashMap<String, LoadedMappings> BY_PATH = new ConcurrentHashMap<>();
        private static final ConcurrentHashMap<Integer, ConcurrentHashMap<String, String>> FALLBACK_CACHES =
                new ConcurrentHashMap<>();

        static LoadedMappings get(final File file) {
            final String key = file.getAbsolutePath();
            final long lastModified = file.lastModified();
            final long length = file.length();

            final LoadedMappings cached = BY_PATH.get(key);
            if (cached != null && cached.lastModified == lastModified && cached.length == length) {
                return cached;
            }

            final Map<String, String> mappings;
            try {
                mappings = RefineMetadataScanner.readMappings(file);
            } catch (final IOException e) {
                throw new UncheckedIOException("Failed to read refine mappings file: " + file, e);
            }

            if (BY_PATH.size() >= MAX_ENTRIES) {
                BY_PATH.clear();
            }
            final LoadedMappings fresh = new LoadedMappings(lastModified, length, mappings);
            BY_PATH.put(key, fresh);
            return fresh;
        }

        static ConcurrentHashMap<String, String> fallbackCacheFor(final RefineFactory factory) {
            if (FALLBACK_CACHES.size() >= MAX_ENTRIES) {
                FALLBACK_CACHES.clear();
            }
            return FALLBACK_CACHES.computeIfAbsent(System.identityHashCode(factory), k -> new ConcurrentHashMap<>());
        }
    }
}
