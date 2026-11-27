package dev.rikka.tools.refine;

import org.gradle.api.provider.Property;
import org.gradle.api.provider.SetProperty;

/**
 * DSL extension ({@code refine { ... }}) for configuring HiddenApiRefinePlugin.
 */
public abstract class RefineExtension {
    /**
     * Scope of classes transformed by HiddenApiRefinePlugin.
     */
    public enum Scope {
        /**
         * Transform only the current module's classes using a fast parallel ScopedArtifacts task
         * with constant-pool pre-filtering. External dependency JARs are not touched.
         * This is the default scope for both application and library modules.
         */
        PROJECT,

        /**
         * Transform both the current module's classes and all external dependency JARs using
         * AGP's ASM instrumentation pipeline (with independent per-JAR artifact transform caching
         * and pre-extracted O(1) refine mappings).
         * Only applicable to non-library modules; library modules always use {@link #PROJECT}.
         */
        ALL
    }

    /**
     * Controls whether HiddenApiRefine transforms only the current module ({@link Scope#PROJECT},
     * default) or also external dependencies ({@link Scope#ALL}).
     */
    public abstract Property<Scope> getScope();

    /**
     * Optional glob patterns (matching {@code /}-separated relative class paths, e.g.
     * {@code "com/composables/**"}) to exclude from bytecode remapping.
     * In {@link Scope#ALL} mode these are also forwarded to AGP's instrumentation excludes.
     */
    public abstract SetProperty<String> getExcludes();
}
