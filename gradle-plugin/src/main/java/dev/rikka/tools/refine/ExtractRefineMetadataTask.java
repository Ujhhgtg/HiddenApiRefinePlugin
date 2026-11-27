package dev.rikka.tools.refine;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;

import java.io.IOException;
import java.util.Map;

/**
 * Extracts {@code @RefineAs} class mappings from the compile classpath into a deterministic,
 * content-hashed mappings file for {@link RefineFactory} when running in
 * {@link RefineExtension.Scope#ALL} mode.
 *
 * <p>Because the output file only changes when {@code @RefineAs} annotations themselves change,
 * Gradle's per-JAR {@code AsmClassesTransform} cache for external dependencies remains valid
 * across normal application code and unrelated dependency edits.
 */
@CacheableTask
public abstract class ExtractRefineMetadataTask extends DefaultTask {
    @Classpath
    public abstract ConfigurableFileCollection getCompileClasspath();

    @OutputFile
    public abstract RegularFileProperty getMappingsFile();

    @TaskAction
    public void execute() throws IOException {
        final Map<String, String> mappings = RefineMetadataScanner.scan(getCompileClasspath().getFiles());
        RefineMetadataScanner.writeMappings(getMappingsFile().get().getAsFile(), mappings);
    }
}
