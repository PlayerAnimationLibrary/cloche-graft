package org.redlance.graft

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import earth.terrarium.cloche.api.target.FabricTarget
import earth.terrarium.cloche.api.target.MinecraftTarget
import earth.terrarium.cloche.api.target.NeoforgeTarget
import org.gradle.api.Action
import org.gradle.api.NamedDomainObjectProvider
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.Configuration
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.plugins.MavenPublishPlugin
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Jar
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.register
import org.redlance.graft.tasks.ConflictMode
import org.redlance.graft.tasks.GraftMergeMetadataTask
import org.redlance.graft.tasks.GraftValidateClassesTask
import javax.inject.Inject

/**
 * Handle returned by `graft.combine(...)`, exposing generated tasks and the final JAR file provider
 * (pointing to the Machete-optimized JAR when Machete is active, or the ShadowJar otherwise).
 */
class CombinedJarHandle internal constructor(
    val name: String,
    val validateTask: TaskProvider<GraftValidateClassesTask>,
    val mergeMetadataTask: TaskProvider<GraftMergeMetadataTask>,
    val shadowTask: TaskProvider<ShadowJar>,
    val output: Provider<RegularFile>,
    /** The Maven publication registered by [CombineSpec.publish], or null when the JAR isn't published. */
    val publication: NamedDomainObjectProvider<MavenPublication>?,
)

/**
 * Configures a combined JAR built around `ShadowJar`, supporting any subset of Cloche targets
 * (multi-loader within one version, multi-version within one loader, or full multi-version + multi-loader).
 */
abstract class CombineSpec @Inject constructor(
    val name: String,
    private val project: Project,
    private val extension: GraftExtension,
) {
    abstract val archiveBaseName: Property<String>
    abstract val attachToAssemble: Property<Boolean>
    abstract val classConflictCheck: Property<ConflictMode>
    abstract val mixinConflictCheck: Property<ConflictMode>
    abstract val ignoreClassConflicts: ListProperty<String>
    abstract val ignoreMixinConfigs: ListProperty<String>
    abstract val fabricDependsOverrides: MapProperty<String, String>
    abstract val neoforgeDependsOverrides: MapProperty<String, String>
    abstract val autoMixinPlugin: Property<Boolean>
    abstract val mergeMixinConfigs: Property<Boolean>
    abstract val optimizeEnabled: Property<Boolean>

    private val selectedTargets = linkedSetOf<MinecraftTarget>()
    private val bundleConfigs = mutableListOf<Configuration>()
    private val shadowActions = mutableListOf<Action<ShadowJar>>()
    private var optimizeConfigure: Action<Task>? = null
    private var publishing: Publishing? = null

    private class Publishing(val artifactId: String, val configure: Action<MavenPublication>)

    init {
        archiveBaseName.convention("${project.name}-$name")
        attachToAssemble.convention(true)
        classConflictCheck.convention(ConflictMode.ERROR)
        mixinConflictCheck.convention(ConflictMode.ERROR)
        ignoreClassConflicts.convention(emptyList())
        ignoreMixinConfigs.convention(emptyList())
        fabricDependsOverrides.convention(emptyMap())
        neoforgeDependsOverrides.convention(emptyMap())
        autoMixinPlugin.convention(true)
        mergeMixinConfigs.convention(true)
        optimizeEnabled.convention(true)
    }

    /** Includes all leaf targets registered under the given Minecraft version (e.g. `26.3:fabric` + `26.3:neoforge`). */
    fun fromVersion(mcVersion: String) {
        val targets = extension.targetsForVersion(mcVersion)
        require(targets.isNotEmpty()) { "No Graft targets registered for Minecraft version '$mcVersion'" }
        selectedTargets.addAll(targets)
    }

    /** Includes all leaf targets across multiple Minecraft versions (multi-version + multi-loader JAR). */
    fun fromVersions(vararg mcVersions: String) {
        mcVersions.forEach(::fromVersion)
    }

    /** Includes all leaf targets for a specific loader across all registered versions (e.g. `"fabric"` or `"neoforge"`). */
    fun fromLoader(loader: String) {
        val targets = extension.targetsForLoader(loader)
        require(targets.isNotEmpty()) { "No Graft targets registered for loader '$loader'" }
        selectedTargets.addAll(targets)
    }

    /** Includes all registered leaf targets across all versions and loaders. */
    fun fromAllTargets() {
        val targets = extension.allLeafTargets()
        require(targets.isNotEmpty()) { "No Graft targets registered yet" }
        selectedTargets.addAll(targets)
    }

    /** Includes specific Cloche [MinecraftTarget]s directly. */
    fun from(vararg targets: MinecraftTarget) {
        selectedTargets.addAll(targets)
    }

    /** Includes additional non-MC configurations (such as `commonModule` with shared subprojects) in the ShadowJar. */
    fun bundle(vararg configurations: Configuration) {
        bundleConfigs.addAll(configurations)
    }

    fun ignoreClassConflicts(vararg patterns: String) {
        ignoreClassConflicts.addAll(*patterns)
    }

    fun ignoreMixinConfigs(vararg configNames: String) {
        ignoreMixinConfigs.addAll(*configNames)
    }

    fun fabricDepends(vararg overrides: Pair<String, String>) {
        overrides.forEach { (k, v) -> fabricDependsOverrides.put(k, v) }
    }

    fun fabricDepends(overrides: Map<String, String>) {
        fabricDependsOverrides.putAll(overrides)
    }

    fun neoforgeDepends(vararg overrides: Pair<String, String>) {
        overrides.forEach { (k, v) -> neoforgeDependsOverrides.put(k, v) }
    }

    fun neoforgeDepends(overrides: Map<String, String>) {
        neoforgeDependsOverrides.putAll(overrides)
    }

    /** Direct customization of the underlying `ShadowJar` task (e.g. `relocate`, `exclude`, manifest attributes). */
    fun shadow(action: Action<ShadowJar>) {
        shadowActions.add(action)
    }

    /** Customizes Machete's `OptimizeJarsTask` when `org.redlance.dima_dencep.gradle.machete` is applied. */
    fun optimize(action: Action<Task>) {
        optimizeEnabled.set(true)
        optimizeConfigure = action
    }

    /**
     * Publishes the combined JAR, with a sources JAR of the selected targets, as the Maven publication named after this
     * block under [artifactId]. It goes to the project's `publishing.repositories`; [configure] customizes it (e.g. `pom`).
     */
    fun publish(artifactId: String, configure: Action<MavenPublication>) {
        check(publishing == null) { "graft.combine(\"$name\") is already published as '${publishing?.artifactId}'" }
        publishing = Publishing(artifactId, configure)
    }

    fun publish(artifactId: String) = publish(artifactId) {}

    internal fun register(): CombinedJarHandle {
        require(selectedTargets.isNotEmpty()) {
            "graft.combine(\"$name\") has no targets selected; call fromVersion(...), fromVersions(...), fromLoader(...), or from(...)."
        }

        val pascal = name.replace(Regex("[^A-Za-z0-9]+"), " ")
            .trim()
            .split(Regex("\\s+"))
            .joinToString("") { part -> part.replaceFirstChar { it.uppercaseChar() } }

        val fabricTargets = selectedTargets.filterIsInstance<FabricTarget>()
        val neoforgeTargets = selectedTargets.filterIsInstance<NeoforgeTarget>()

        val validateTask = project.tasks.register<GraftValidateClassesTask>("validate${pascal}Classes") {
            group = "verification"
            description = "Validates bytecode and mixin config compatibility in combined JAR '${this@CombineSpec.name}'."
            conflictMode.set(this@CombineSpec.classConflictCheck)
            mixinConflictMode.set(this@CombineSpec.mixinConflictCheck)
            ignorePatterns.set(this@CombineSpec.ignoreClassConflicts)
            ignoreMixinConfigs.set(this@CombineSpec.ignoreMixinConfigs)
            autoMixinPlugin.set(this@CombineSpec.autoMixinPlugin)
            reportFile.set(project.layout.buildDirectory.file("graft/${this@CombineSpec.name}/class-validation-report.txt"))

            for (target in selectedTargets) {
                val jarFileProvider = target.finalJar.flatMap { it.archiveFile }
                targetJars.put(target.name, jarFileProvider.map { it.asFile })
                inputJarFiles.from(jarFileProvider)
                targetNames.add(target.name)
                val loaderName = when (target) {
                    is FabricTarget -> "fabric"
                    is NeoforgeTarget -> "neoforge"
                    else -> target.loaderName
                }
                targetLoaders.put(target.name, loaderName)
                targetMcVersions.put(target.name, target.minecraftVersion)
            }
        }

        val mergeMetadataTask = project.tasks.register<GraftMergeMetadataTask>("merge${pascal}Metadata") {
            group = "build"
            description = "Merges mod metadata, JiJ manifests, services, mixins, and AW/AT files for combined JAR '${this@CombineSpec.name}'."
            modId.set(extension.modId)
            fabricDependsOverrides.set(this@CombineSpec.fabricDependsOverrides)
            neoforgeDependsOverrides.set(this@CombineSpec.neoforgeDependsOverrides)
            autoMixinPlugin.set(this@CombineSpec.autoMixinPlugin)
            mergeMixinConfigs.set(this@CombineSpec.mergeMixinConfigs)
            outputDir.set(project.layout.buildDirectory.dir("graft/${this@CombineSpec.name}/merged-metadata"))
            mixinReportFile.set(project.layout.buildDirectory.file("graft/${this@CombineSpec.name}/mixin-rules-report.txt"))

            for (target in selectedTargets) {
                val jarFileProvider = target.finalJar.flatMap { it.archiveFile }
                targetJars.put(target.name, jarFileProvider.map { it.asFile })
                val loaderName = when (target) {
                    is FabricTarget -> "fabric"
                    is NeoforgeTarget -> "neoforge"
                    else -> target.loaderName
                }
                targetLoaders.put(target.name, loaderName)
                targetMcVersions.put(target.name, target.minecraftVersion)
                targetClasspathJars.put(
                    target.name,
                    project.provider {
                        target.sourceSet.compileClasspath.files.filter { it.isFile && it.extension.equals("jar", true) }
                    },
                )
            }

            for (ft in fabricTargets) {
                fabricJars.from(ft.finalJar.flatMap { it.archiveFile })
            }
            for (nt in neoforgeTargets) {
                neoforgeJars.from(nt.finalJar.flatMap { it.archiveFile })
            }
            for (cfg in bundleConfigs) {
                bundleJars.from(cfg)
            }
        }

        val hasMachete = project.plugins.hasPlugin(MacheteIntegration.PLUGIN_ID) && optimizeEnabled.get()

        val shadowTask = project.tasks.register<ShadowJar>("shadowJar$pascal") {
            group = "build"
            description = "Assembles combined ShadowJar '$name' from ${selectedTargets.joinToString { it.name }}."
            dependsOn(validateTask, mergeMetadataTask)

            if (bundleConfigs.isNotEmpty()) {
                configurations.set(bundleConfigs)
            }

            // Exclude files replaced by GraftMergeMetadataTask when reading raw target JARs
            val mergedExcludes = buildList {
                add("fabric.mod.json")
                add("META-INF/neoforge.mods.toml")
                add("META-INF/jarjar/metadata.json")
                add("META-INF/services/**")
                add("*.accessWidener")
                add("*.accesswidener")
                add("META-INF/accesstransformer.cfg")
                add("*.ct")
                add("*.classtweaker")
                if (this@CombineSpec.autoMixinPlugin.get() || this@CombineSpec.mergeMixinConfigs.get()) {
                    add("*.mixins.json")
                    add("**/*.mixins.json")
                }
            }

            // Copy merged metadata/services/AW/AT/jarjar FIRST so DuplicatesStrategy.EXCLUDE keeps
            // merged files over any unmerged duplicates coming from bundleConfigs
            from(mergeMetadataTask.map { it.outputDir })

            for (target in selectedTargets) {
                from(target.finalJar.map { project.zipTree(it.archiveFile) }) {
                    exclude(mergedExcludes)
                }
            }

            archiveBaseName.set(this@CombineSpec.archiveBaseName)
            archiveClassifier.set(if (hasMachete) "fat" else "")
            duplicatesStrategy = DuplicatesStrategy.EXCLUDE

            // Unify NeoForge JiJ JARs into META-INF/jars/ alongside Fabric JiJ JARs
            filesMatching("META-INF/jarjar/*.jar") {
                path = path.replace("META-INF/jarjar/", "META-INF/jars/")
                duplicatesStrategy = DuplicatesStrategy.EXCLUDE
            }

            shadowActions.forEach { it.execute(this) }
        }

        val finalOutput: Provider<RegularFile> = if (hasMachete) {
            val outFile = this@CombineSpec.archiveBaseName.flatMap { base ->
                project.layout.buildDirectory.file("libs/$base-${project.version}.jar")
            }
            val optTask = MacheteIntegration.registerOptimizeTask(
                project = project,
                taskName = "optimizeJar$pascal",
                inputJar = shadowTask.flatMap { it.archiveFile },
                outputJar = outFile,
                configure = optimizeConfigure,
            )
            if (attachToAssemble.get()) {
                project.tasks.named("assemble") { dependsOn(optTask) }
            }
            optTask.flatMap { it.output }
        } else {
            if (attachToAssemble.get()) {
                project.tasks.named("assemble") { dependsOn(shadowTask) }
            }
            shadowTask.flatMap { it.archiveFile }
        }

        return CombinedJarHandle(
            name = name,
            validateTask = validateTask,
            mergeMetadataTask = mergeMetadataTask,
            shadowTask = shadowTask,
            output = finalOutput,
            publication = publishing?.let { registerPublication(it, pascal, finalOutput) },
        )
    }

    private fun registerPublication(
        publishing: Publishing,
        pascal: String,
        jar: Provider<RegularFile>,
    ): NamedDomainObjectProvider<MavenPublication> {
        project.pluginManager.apply(MavenPublishPlugin::class.java)

        val sourcesTask = project.tasks.register<Jar>("sourcesJar$pascal") {
            group = "build"
            description = "Assembles the sources of combined JAR '${this@CombineSpec.name}'."
            archiveBaseName.set(this@CombineSpec.archiveBaseName)
            archiveClassifier.set("sources")
            duplicatesStrategy = DuplicatesStrategy.EXCLUDE

            // Each target's layers, then the target, in the order shadowJar takes the targets' JARs
            for (target in selectedTargets) {
                for (common in extension.cloche.commonTargets) {
                    from(common.dependents.map { if (target in it) common.sourceSet.allSource else emptyList<Any>() })
                }
                from(target.sourceSet.allSource)
            }
        }

        extension.exemptFromArtifactIdCheck(name)
        return project.extensions.getByType<PublishingExtension>().publications.register(name, MavenPublication::class.java) {
            artifactId = publishing.artifactId
            artifact(jar)
            artifact(sourcesTask)
            publishing.configure.execute(this)
        }
    }
}
