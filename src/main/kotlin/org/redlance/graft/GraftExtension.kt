package org.redlance.graft

import earth.terrarium.cloche.ClocheExtension
import earth.terrarium.cloche.api.target.CommonTarget
import earth.terrarium.cloche.api.target.MinecraftTarget
import earth.terrarium.cloche.api.target.compilation.ClocheDependencyHandler
import org.gradle.api.Action
import org.gradle.api.InvalidUserCodeException
import org.gradle.api.Project
import org.gradle.api.artifacts.ModuleDependency
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.findByType
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.withType
import javax.inject.Inject

private const val CLOCHE_ARTIFACT_ID_FLAG = "earth.terrarium.cloche.allow-maven-artifact-id"

/**
 * Root DSL extension (`graft { ... }`) for ergonomic Variant B 2D Cloche projects,
 * vanilla Minecraft libraries, JUnit target wiring, and multi-loader/multi-version ShadowJar combining.
 */
abstract class GraftExtension @Inject constructor(
    private val project: Project,
    internal val cloche: ClocheExtension,
) {
    abstract val modId: Property<String>
    abstract val staticMetadata: Property<Boolean>
    abstract val defaultRuns: Property<Boolean>
    abstract val disableDefaultShadowJar: Property<Boolean>
    abstract val interfaceInjection: Property<Boolean>
    abstract val autoDiscoverMixins: Property<Boolean>
    abstract val metadataExpandFiles: ListProperty<String>

    internal val globalExpandProps = linkedMapOf<String, Any>()
    internal val sharedCommonIncludes = mutableListOf<Action<ClocheDependencyHandler>>()
    internal val sharedFabricIncludes = mutableListOf<Action<ClocheDependencyHandler>>()
    internal val sharedNeoforgeIncludes = mutableListOf<Action<ClocheDependencyHandler>>()

    internal var rootCommonTarget: CommonTarget? = null
        private set
    internal var fabricCommonTarget: CommonTarget? = null
        private set
    internal var neoforgeCommonTarget: CommonTarget? = null
        private set

    private val sharedLayers = linkedMapOf<String, CommonLayerSpec>()
    private val versionSpecs = linkedMapOf<String, VersionSpec>()
    private val leafTargetsByVersion = linkedMapOf<String, MutableList<MinecraftTarget>>()
    private val leafTargetsByLoader = linkedMapOf<String, MutableList<MinecraftTarget>>()
    private val leafTargetsByName = linkedMapOf<String, MinecraftTarget>()
    private val combinedHandles = linkedMapOf<String, CombinedJarHandle>()
    internal val combinedPublications = linkedSetOf<String>()

    init {
        staticMetadata.convention(true)
        defaultRuns.convention(true)
        disableDefaultShadowJar.convention(true)
        interfaceInjection.convention(true)
        autoDiscoverMixins.convention(true)
        metadataExpandFiles.convention(listOf("fabric.mod.json", "META-INF/neoforge.mods.toml"))
    }

    fun expand(vararg pairs: Pair<String, Any>) {
        globalExpandProps.putAll(pairs)
    }

    fun expand(properties: Map<String, Any>) {
        globalExpandProps.putAll(properties)
    }

    /** Configures shared `common` target (`src/main`) plus optional shared JiJ `include`s propagated to all leaf targets. */
    fun common(action: Action<CommonLayerSpec>): CommonTarget {
        val target = cloche.common {
            withSourcesJar()
        }
        rootCommonTarget = target
        bridgeCommonBuckets(target)
        val spec = project.objects.newInstance(CommonLayerSpec::class.java, target, sharedCommonIncludes)
        action.execute(spec)
        return target
    }

    /** Configures shared Fabric layer (`src/fabric`) inherited by every `<version>:fabric` target. */
    fun fabric(action: Action<CommonLayerSpec>): CommonTarget {
        val target = ensureFabricCommon()
        val spec = project.objects.newInstance(CommonLayerSpec::class.java, target, sharedFabricIncludes)
        action.execute(spec)
        return target
    }

    /** Configures shared NeoForge layer (`src/neoforge`) inherited by every `<version>:neoforge` target. */
    fun neoforge(action: Action<CommonLayerSpec>): CommonTarget {
        val target = ensureNeoforgeCommon()
        val spec = project.objects.newInstance(CommonLayerSpec::class.java, target, sharedNeoforgeIncludes)
        action.execute(spec)
        return target
    }

    /**
     * Declares an intermediate shared common layer (analogous to Kotlin Multiplatform's `nonWebMain` /
     * `appleMain`) that can be inherited by any subset of `version(...)` or other `shared(...)` layers
     * via `dependsOn(...)`.
     *
     * Cloche builds its API stub strictly from the intersection of targets depending on this layer.
     */
    fun shared(name: String, dir: String, action: Action<CommonLayerSpec>): CommonLayerSpec {
        val spec = sharedLayers.computeIfAbsent(name) {
            val target = cloche.common(name) {
                withSourcesJar()
                sourceSet.useDir(dir)
            }
            bridgeCommonBuckets(target)
            project.objects.newInstance(
                CommonLayerSpec::class.java,
                target,
                mutableListOf<Action<ClocheDependencyHandler>>(),
            )
        }
        action.execute(spec)
        return spec
    }

    fun shared(name: String, action: Action<CommonLayerSpec>): CommonLayerSpec = shared(name, "src/$name", action)

    fun shared(name: String): CommonLayerSpec = shared(name, "src/$name", Action {})

    /** Declares a Minecraft version row (`src/<mcVersion>/{common,fabric,neoforge}`) in the Variant B matrix. */
    fun version(mcVersion: String, action: Action<VersionSpec>): VersionSpec {
        val spec = versionSpecs.computeIfAbsent(mcVersion) {
            project.objects.newInstance(VersionSpec::class.java, mcVersion, project, cloche, this)
        }
        action.execute(spec)
        return spec
    }

    /** Configures a pure Minecraft vanilla library module (such as `:emotesMc`). */
    fun vanillaLibrary(action: Action<VanillaLibrarySpec>) {
        val spec = project.objects.newInstance(VanillaLibrarySpec::class.java, project, cloche)
        action.execute(spec)
        spec.apply()
    }

    /**
     * Registers a combined JAR pipeline built around `ShadowJar` (with ASM bytecode validation,
     * smart metadata/services/JiJ/AW/AT merging, and optional Machete optimization).
     */
    fun combine(name: String, action: Action<CombineSpec>): CombinedJarHandle {
        val spec = project.objects.newInstance(CombineSpec::class.java, name, project, this)
        action.execute(spec)
        val handle = spec.register()
        combinedHandles[name] = handle
        return handle
    }

    fun combined(name: String): CombinedJarHandle =
        combinedHandles[name] ?: error("No combined JAR named '$name' registered in graft")

    /**
     * Wires Gradle's standard `sourceSets.test` JUnit tests to compile and run against a specific Cloche target
     * (e.g. `junitTests("26.3:fabric")`).
     */
    fun junitTests(targetName: String, useJUnitPlatform: Boolean = true) {
        val target = leafTargetsByName[targetName]
            ?: error("Unknown Graft target '$targetName'. Registered targets: ${leafTargetsByName.keys}")
        junitTests(target, useJUnitPlatform)
    }

    fun junitTests(target: MinecraftTarget, useJUnitPlatform: Boolean = true) {
        val javaExt = project.extensions.getByType<JavaPluginExtension>()
        javaExt.sourceSets.named(SourceSet.TEST_SOURCE_SET_NAME) {
            compileClasspath += target.sourceSet.output + target.sourceSet.compileClasspath
            runtimeClasspath += target.sourceSet.output + target.sourceSet.runtimeClasspath
        }
        if (useJUnitPlatform) {
            project.tasks.withType<Test>().configureEach {
                useJUnitPlatform()
            }
        }
    }

    /** Convenience helper to reference a Graft `vanillaLibrary` sibling project (`graftLibrary(":emotesMc")`). */
    fun graftLibrary(path: String): ProjectDependency = project.dependencies.graftLibrary(project, path)

    /** Groovy-friendly helper equivalent to Kotlin's `ModuleDependency.excludeMinecraftLibs()`. */
    fun excludeMinecraftLibs(dependency: ModuleDependency) {
        dependency.excludeMinecraftLibs()
    }

    internal fun allCommonTargets(): List<CommonTarget> = buildList {
        rootCommonTarget?.let(::add)
        fabricCommonTarget?.let(::add)
        neoforgeCommonTarget?.let(::add)
        sharedLayers.values.forEach { add(it.target) }
        versionSpecs.values.forEach { add(it.commonTarget) }
    }

    /**
     * Automatically discovers `*.mixins.json` files placed in the root of any registered layer's
     * `resources/` directory so users don't have to repeat `mixins.from(...)` for every layer.
     */
    internal fun discoverMixins() {
        fun scan(sourceSet: SourceSet, mixins: ConfigurableFileCollection) {
            val existing = mixins.files.map { it.canonicalPath }.toHashSet()
            for (resDir in sourceSet.resources.srcDirs) {
                if (!resDir.isDirectory) continue
                val found = resDir.listFiles { f -> f.isFile && f.name.endsWith(".mixins.json") }
                    ?.sortedBy { it.name }
                    .orEmpty()
                for (f in found) {
                    if (existing.add(f.canonicalPath)) {
                        mixins.from(f)
                    }
                }
            }
        }
        for (common in allCommonTargets()) {
            scan(common.sourceSet, common.mixins)
        }
        for (leaf in allLeafTargets()) {
            scan(leaf.sourceSet, leaf.mixins)
        }
    }

    internal fun ensureFabricCommon(): CommonTarget {
        return fabricCommonTarget ?: cloche.common("fabric") {
            withSourcesJar()
            sourceSet.useDir("src/fabric")
        }.also {
            fabricCommonTarget = it
            bridgeCommonBuckets(it)
        }
    }

    internal fun ensureNeoforgeCommon(): CommonTarget {
        return neoforgeCommonTarget ?: cloche.common("neoforge") {
            withSourcesJar()
            sourceSet.useDir("src/neoforge")
        }.also {
            neoforgeCommonTarget = it
            bridgeCommonBuckets(it)
        }
    }

    /**
     * Cloche places non-mod dependencies declared inside `common.dependencies { ... }` into separate
     * `*common*` bucket configurations (`commonApi`, `commonImplementation`, `commonCompileOnly`,
     * `commonCompileOnlyApi`) without attaching them to the common sourceSet's own `api`/`implementation`/
     * `compileOnly`/`compileOnlyApi` configurations. Bridging them avoids duplicating shared project
     * dependencies at top-level `dependencies {}` so `:compileJava` and IDE see them directly.
     */
    internal fun bridgeCommonBuckets(target: CommonTarget) {
        project.afterEvaluate {
            val ss = target.sourceSet
            val prefix = if (ss.name == SourceSet.MAIN_SOURCE_SET_NAME) "common" else "${ss.name}Common"
            val pairs = listOf(
                ss.implementationConfigurationName to "${prefix}Implementation",
                ss.apiConfigurationName to "${prefix}Api",
                ss.compileOnlyConfigurationName to "${prefix}CompileOnly",
                ss.compileOnlyApiConfigurationName to "${prefix}CompileOnlyApi",
            )
            for ((targetCfgName, bucketName) in pairs) {
                val targetCfg = configurations.findByName(targetCfgName)
                val bucketCfg = configurations.findByName(bucketName)
                if (targetCfg != null && bucketCfg != null && targetCfg !== bucketCfg) {
                    targetCfg.extendsFrom(bucketCfg)
                }
            }
        }
    }

    /**
     * Cloche throws for every Maven publication whose artifactId isn't its project's name, because it names the
     * capabilities of `components["java"]` after the project. A combined JAR has no such capabilities, so Graft opts in
     * to Cloche's flag and keeps the rule itself in every Cloche project the flag reaches, subprojects included since
     * they inherit it. A flag the build sets itself is left to Cloche.
     */
    internal fun exemptFromArtifactIdCheck(publication: String) {
        combinedPublications.add(publication)
        // Set by the build, or by the Graft of a parent project whose check covers this one
        if (project.findProperty(CLOCHE_ARTIFACT_ID_FLAG) != null) return

        project.extensions.extraProperties[CLOCHE_ARTIFACT_ID_FLAG] = true
        project.gradle.projectsEvaluated { project.allprojects.forEach(::requireProjectArtifactIds) }
    }

    private fun requireProjectArtifactIds(target: Project) {
        // A project that sets the flag itself, or sits under one that does, leaves the rule to Cloche
        val setByBuild = generateSequence(target) { it.parent }
            .takeWhile { it !== project }
            .any { it.extensions.extraProperties.has(CLOCHE_ARTIFACT_ID_FLAG) }
        if (setByBuild || target.extensions.findByType<ClocheExtension>() == null) return
        val publishing = target.extensions.findByType<PublishingExtension>() ?: return
        val exempt = target.extensions.findByType<GraftExtension>()?.combinedPublications.orEmpty()

        publishing.publications.withType<MavenPublication>().forEach {
            if (it.name !in exempt && it.artifactId != target.name) {
                throw InvalidUserCodeException(
                    "artifactId '${it.artifactId}' set for publication '${it.name}' in $target. Cloche names the " +
                        "capabilities of components[\"java\"] after the project; publish a combined JAR under another " +
                        "artifactId with graft.combine(...) { publish(...) } instead.",
                )
            }
        }
    }

    internal fun registerLeafTarget(mcVersion: String, loader: String, target: MinecraftTarget) {
        leafTargetsByVersion.computeIfAbsent(mcVersion) { mutableListOf() }.add(target)
        leafTargetsByLoader.computeIfAbsent(loader) { mutableListOf() }.add(target)
        leafTargetsByName[target.name] = target
    }

    internal fun targetsForVersion(mcVersion: String): List<MinecraftTarget> =
        leafTargetsByVersion[mcVersion]?.toList().orEmpty()

    internal fun targetsForLoader(loader: String): List<MinecraftTarget> =
        leafTargetsByLoader[loader]?.toList().orEmpty()

    internal fun allLeafTargets(): List<MinecraftTarget> =
        leafTargetsByName.values.toList()
}

/**
 * Wrapper around a Cloche [CommonTarget] (`common`, `fabric`, `neoforge`) adding `includes { ... }`
 * so shared Jar-in-Jar dependencies can be declared once and propagated to every descendant leaf target.
 */
abstract class CommonLayerSpec @Inject constructor(
    val target: CommonTarget,
    internal val includeCollector: MutableList<Action<ClocheDependencyHandler>>,
) {
    val accessWideners get() = target.accessWideners
    val mixins get() = target.mixins
    val sourceSet get() = target.sourceSet

    internal val parentLayers = linkedSetOf<CommonLayerSpec>()

    /** Customizes the source directory for this layer (`<path>/java` and `<path>/resources`). */
    fun dir(path: String) {
        target.sourceSet.useDir(path)
    }

    /** Declares parent intermediate shared layers inherited by this layer. */
    fun dependsOn(vararg parents: CommonLayerSpec) {
        for (parent in parents) {
            parentLayers.add(parent)
            target.dependsOn(parent.target)
        }
    }

    /** Declares raw Cloche [CommonTarget] parents inherited by this layer. */
    fun dependsOn(vararg parents: CommonTarget) {
        target.dependsOn(*parents)
    }

    fun dependencies(action: Action<ClocheDependencyHandler>) {
        target.dependencies(action)
    }

    /** Declares Jar-in-Jar `include(...)` dependencies propagated to all leaf targets inheriting this layer. */
    fun includes(action: Action<ClocheDependencyHandler>) {
        includeCollector.add(action)
    }

    /** Direct escape hatch to the underlying Cloche [CommonTarget]. */
    fun cloche(action: Action<CommonTarget>) {
        action.execute(target)
    }

    internal fun collectTransitiveLayers(out: LinkedHashSet<CommonLayerSpec> = linkedSetOf()): LinkedHashSet<CommonLayerSpec> {
        for (parent in parentLayers) {
            parent.collectTransitiveLayers(out)
        }
        out.add(this)
        return out
    }
}
