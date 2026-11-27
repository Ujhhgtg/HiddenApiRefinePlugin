package dev.rikka.tools.refine;

import com.android.build.api.artifact.ScopedArtifact;
import com.android.build.api.instrumentation.InstrumentationScope;
import com.android.build.api.variant.AndroidComponentsExtension;
import com.android.build.api.variant.Component;
import com.android.build.api.variant.LibraryAndroidComponentsExtension;
import com.android.build.api.variant.ScopedArtifacts;
import kotlin.Unit;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.tasks.TaskProvider;

import javax.annotation.Nonnull;
import java.util.Set;

/**
 * Gradle plugin that performs hidden API class renaming based on {@link RefineAs} metadata.
 */
@SuppressWarnings("unused")
public class RefinePlugin implements Plugin<Project> {
    @Override
    public void apply(@Nonnull final Project target) {
        if (!target.getPlugins().hasPlugin("com.android.base")) {
            throw new GradleException("This plugin must be applied after `com.android.application` or `com.android.library`.");
        }

        final RefineExtension extension = target.getExtensions().create("refine", RefineExtension.class);
        extension.getScope().convention(RefineExtension.Scope.PROJECT);

        final AndroidComponentsExtension<?, ?, ?> components = target.getExtensions().getByType(AndroidComponentsExtension.class);
        final boolean isLibrary = components instanceof LibraryAndroidComponentsExtension;

        components.onVariants(components.selector().all(), variant -> {
            final RefineExtension.Scope configuredScope = isLibrary
                    ? RefineExtension.Scope.PROJECT
                    : extension.getScope().get();
            final Set<String> excludes = extension.getExcludes().get();

            for (final Component component : variant.getComponents()) {
                if (configuredScope == RefineExtension.Scope.PROJECT) {
                    configureProjectScope(target, component, excludes);
                } else {
                    configureAllScope(target, component, excludes);
                }
            }
        });
    }

    private static void configureProjectScope(
            final Project target,
            final Component component,
            final Set<String> excludes
    ) {
        final TaskProvider<RefineClassesTask> refineTask = target.getTasks().register(
                taskName("refine", component.getName(), "Classes"),
                RefineClassesTask.class,
                task -> {
                    task.getCompileClasspath().from(component.getCompileClasspath());
                    if (!excludes.isEmpty()) {
                        task.getExcludes().set(excludes);
                    }
                }
        );

        component.getArtifacts()
                .forScope(ScopedArtifacts.Scope.PROJECT)
                .use(refineTask)
                .toTransform(
                        ScopedArtifact.CLASSES.INSTANCE,
                        RefineClassesTask::getInputJars,
                        RefineClassesTask::getInputDirs,
                        RefineClassesTask::getOutputJar
                );
    }

    private static void configureAllScope(
            final Project target,
            final Component component,
            final Set<String> excludes
    ) {
        final TaskProvider<ExtractRefineMetadataTask> extractTask = target.getTasks().register(
                taskName("extract", component.getName(), "RefineMetadata"),
                ExtractRefineMetadataTask.class,
                task -> {
                    task.getCompileClasspath().from(component.getCompileClasspath());
                    task.getMappingsFile().set(
                            target.getLayout().getBuildDirectory().file(
                                    "intermediates/hidden_api_refine/" + component.getName() + "/mappings.txt"
                            )
                    );
                }
        );

        if (!excludes.isEmpty()) {
            component.getInstrumentation().getExcludes().addAll(excludes);
        }

        component.getInstrumentation().transformClassesWith(
                RefineFactory.class,
                InstrumentationScope.ALL,
                parameters -> {
                    parameters.getMappingsFile().set(
                            extractTask.flatMap(ExtractRefineMetadataTask::getMappingsFile)
                    );
                    return Unit.INSTANCE;
                }
        );
    }

    private static String taskName(final String prefix, final String componentName, final String suffix) {
        if (componentName == null || componentName.isEmpty()) {
            return prefix + suffix;
        }
        return prefix + Character.toUpperCase(componentName.charAt(0)) + componentName.substring(1) + suffix;
    }
}
