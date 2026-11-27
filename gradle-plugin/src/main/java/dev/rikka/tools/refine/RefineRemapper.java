package dev.rikka.tools.refine;

import com.android.build.api.instrumentation.ClassContext;
import com.android.build.api.instrumentation.ClassData;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

class RefineRemapper extends Remapper {
    private static final String REFINE_NS_DOT_PREFIX = RefineProcessor.REFINE_NS_PACKAGE + ".";

    private final Map<String, String> precomputedMappings;
    private final ClassContext fallbackContext;
    private final ConcurrentHashMap<String, String> fallbackCache;

    /**
     * Fast-path constructor backed by pre-discovered {@code fromInternalName -> toInternalName}
     * mappings. Performs O(1) hash lookups with zero {@link ClassContext#loadClassData} calls.
     */
    RefineRemapper(final Map<String, String> mappings) {
        this.precomputedMappings = mappings;
        this.fallbackContext = null;
        this.fallbackCache = null;
    }

    /**
     * Fallback constructor using {@link ClassContext} with a shared positive+negative cache
     * (used only if precomputed mappings were not supplied).
     */
    RefineRemapper(final ClassContext context, final ConcurrentHashMap<String, String> cache) {
        this.precomputedMappings = null;
        this.fallbackContext = context;
        this.fallbackCache = cache;
    }

    @Override
    public String map(final String typeName) {
        if (precomputedMappings != null) {
            final String mapped = precomputedMappings.get(typeName);
            return mapped != null ? mapped : typeName;
        }

        final String cached = fallbackCache.get(typeName);
        if (cached != null) {
            return cached;
        }

        final String resolved = resolveViaContext(typeName);
        fallbackCache.putIfAbsent(typeName, resolved);
        return resolved;
    }

    private String resolveViaContext(final String typeName) {
        final ClassData data = fallbackContext.loadClassData(
                typeName.replace('/', '.') + "$" + RefineProcessor.REFINE_METADATA_CLASS_NAME
        );
        if (data == null) {
            return typeName;
        }

        if (data.getClassAnnotations().contains(RefineProcessor.Descriptor.class.getName())) {
            final String to = data.getClassAnnotations().stream()
                    .filter(a -> a.startsWith(REFINE_NS_DOT_PREFIX))
                    .findFirst()
                    .orElseThrow(() -> new UnsupportedOperationException("Use deprecated refine class " + data.getClassName()));

            return to.substring(REFINE_NS_DOT_PREFIX.length()).replace('.', '/');
        }

        return typeName;
    }

    @Override
    public String mapInnerClassName(final String name, final String ownerName, final String innerName) {
        final String result = super.mapInnerClassName(name, ownerName, innerName);

        if (innerName != null && innerName.startsWith("$") && result != null && !result.startsWith("$")) {
            return "$" + result;
        }

        return result;
    }

    static byte[] transformClass(final byte[] originalBytes, final RefineRemapper remapper) {
        final ClassReader reader = new ClassReader(originalBytes);
        final ClassWriter writer = new ClassWriter(0);
        final ClassVisitor visitor = new ClassRemapper(Opcodes.ASM9, writer, remapper) {};
        reader.accept(visitor, 0);
        return writer.toByteArray();
    }
}
