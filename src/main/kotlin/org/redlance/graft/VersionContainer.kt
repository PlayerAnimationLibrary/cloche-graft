package org.redlance.graft

import earth.terrarium.cloche.ClocheExtension
import earth.terrarium.cloche.api.target.CommonTarget
import earth.terrarium.cloche.api.target.FabricTarget
import earth.terrarium.cloche.api.target.MinecraftTarget
import earth.terrarium.cloche.api.target.NeoforgeTarget
import earth.terrarium.cloche.api.target.compilation.ClocheDependencyHandler
import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.kotlin.dsl.named
import org.gradle.language.jvm.tasks.ProcessResources
import javax.inject.Inject

/**
 * Configures one Minecraft version row in the Variant B 2D matrix:
 * - `src/<mcVersion>/common`   -> `common("<mcVersion>:common")`
 * - `src/<mcVersion>/fabric`   -> `fabric("<mcVersion>:fabric")`
 * - `src/<mcVersion>/neoforge` -> `neoforge("<mcVersion>:neoforge")`
 */
abstract class VersionSpec @Inject constructor(
    val mcVersion: String,
    private val project: Project,
    private val cloche: ClocheExtension,
    private val extension: GraftExtension,
) {
    val commonTarget: CommonTarget = cloche.common("$mcVersion:common") {
        withSourcesJar()
        sourceSet.useDir("src/$mcVersion/common")
    }.also {
        extension.bridgeCommonBuckets(it)
    }

    var fabricTarget: FabricTarget? = null
        private set

    var neoforgeTarget: NeoforgeTarget? = null
        private set

    internal val expandProps = linkedMapOf<String, Any>()
    private val sharedLayers = linkedSetOf<CommonLayerSpec>()
    private val rawSharedTargets = linkedSetOf<CommonTarget>()

    /** All leaf [MinecraftTarget]s registered under this version. */
    val targets: List<MinecraftTarget>
        get() = listOfNotNull(fabricTarget, neoforgeTarget)

    /**
     * Makes this version row (`<mcVersion>:common`, `<mcVersion>:fabric`, `<mcVersion>:neoforge`)
     * inherit from one or more intermediate `graft.shared(...)` layers.
     */
    fun dependsOn(vararg layers: CommonLayerSpec) {
        for (layer in layers) {
            for (resolved in layer.collectTransitiveLayers()) {
                if (sharedLayers.add(resolved)) {
                    commonTarget.dependsOn(resolved.target)
                    fabricTarget?.apply {
                        dependsOn(resolved.target)
                        dependencies { resolved.includeCollector.forEach { it.execute(this) } }
                    }
                    neoforgeTarget?.apply {
                        dependsOn(resolved.target)
                        dependencies { resolved.includeCollector.forEach { it.execute(this) } }
                    }
                }
            }
        }
    }

    /** Makes this version row inherit from raw Cloche [CommonTarget]s. */
    fun dependsOn(vararg targets: CommonTarget) {
        for (t in targets) {
            if (rawSharedTargets.add(t)) {
                commonTarget.dependsOn(t)
                fabricTarget?.dependsOn(t)
                neoforgeTarget?.dependsOn(t)
            }
        }
    }

    fun expand(vararg pairs: Pair<String, Any>) {
        expandProps.putAll(pairs)
    }

    fun expand(properties: Map<String, Any>) {
        expandProps.putAll(properties)
    }

    fun common(action: Action<CommonTarget>) {
        action.execute(commonTarget)
    }

    fun fabric(action: Action<FabricVersionTargetSpec>): FabricTarget {
        val fabricCommon = extension.ensureFabricCommon()
        val target = fabricTarget ?: cloche.fabric("$mcVersion:fabric") {
            dependsOn(fabricCommon, commonTarget)
            sharedLayers.forEach { dependsOn(it.target) }
            rawSharedTargets.forEach { dependsOn(it) }
            minecraftVersion.set(mcVersion)
            sourceSet.useDir("src/$mcVersion/fabric")
            includedClient()
            withSourcesJar()

            if (extension.defaultRuns.get()) {
                runs {
                    client()
                    server()
                }
            }

            dependencies {
                extension.sharedCommonIncludes.forEach { it.execute(this) }
                extension.sharedFabricIncludes.forEach { it.execute(this) }
                sharedLayers.forEach { layer -> layer.includeCollector.forEach { it.execute(this) } }
            }
        }.also {
            fabricTarget = it
            extension.registerLeafTarget(mcVersion, "fabric", it)
            wireExpand(it)
        }

        val spec = project.objects.newInstance(FabricVersionTargetSpec::class.java, target)
        action.execute(spec)
        spec.applyTo(target)
        return target
    }

    fun neoforge(action: Action<NeoforgeVersionTargetSpec>): NeoforgeTarget {
        val neoforgeCommon = extension.ensureNeoforgeCommon()
        val target = neoforgeTarget ?: cloche.neoforge("$mcVersion:neoforge") {
            dependsOn(neoforgeCommon, commonTarget)
            sharedLayers.forEach { dependsOn(it.target) }
            rawSharedTargets.forEach { dependsOn(it) }
            minecraftVersion.set(mcVersion)
            sourceSet.useDir("src/$mcVersion/neoforge")
            withSourcesJar()

            if (extension.defaultRuns.get()) {
                runs {
                    client()
                    server()
                }
            }

            dependencies {
                extension.sharedCommonIncludes.forEach { it.execute(this) }
                extension.sharedNeoforgeIncludes.forEach { it.execute(this) }
                sharedLayers.forEach { layer -> layer.includeCollector.forEach { it.execute(this) } }
            }
        }.also {
            neoforgeTarget = it
            extension.registerLeafTarget(mcVersion, "neoforge", it)
            wireExpand(it)
        }

        val spec = project.objects.newInstance(NeoforgeVersionTargetSpec::class.java, target)
        action.execute(spec)
        spec.applyTo(target)
        return target
    }

    private fun wireExpand(target: MinecraftTarget) {
        project.tasks.named<ProcessResources>(target.sourceSet.processResourcesTaskName) {
            doFirst {
                // properties resolved at configuration time below; no-op
            }
        }
        project.afterEvaluate {
            if (!extension.staticMetadata.get()) return@afterEvaluate
            val mixinNames = collectTargetMixinNames(target)
            val resolved = linkedMapOf<String, Any>()
            resolved["version"] = project.version.toString()
            resolved["minecraft_version"] = mcVersion
            resolved["graft_fabric_mixins"] = "[${mixinNames.joinToString(", ") { "\"$it\"" }}]"
            resolved["graft_neoforge_mixins"] = mixinNames.joinToString("\n\n") { "[[mixins]]\nconfig = \"$it\"" }
            resolved.putAll(extension.globalExpandProps)
            resolved.putAll(expandProps)

            project.tasks.named<ProcessResources>(target.sourceSet.processResourcesTaskName) {
                inputs.properties(resolved)
                filesMatching(extension.metadataExpandFiles.get()) {
                    expand(resolved)
                }
            }
        }
    }

    private fun collectTargetMixinNames(target: MinecraftTarget): List<String> {
        val names = linkedSetOf<String>()
        fun addFrom(common: CommonTarget?) {
            common?.mixins?.files?.forEach { if (it.name.isNotBlank()) names.add(it.name) }
        }
        addFrom(extension.rootCommonTarget)
        when (target) {
            is FabricTarget -> addFrom(extension.fabricCommonTarget)
            is NeoforgeTarget -> addFrom(extension.neoforgeCommonTarget)
        }
        sharedLayers.forEach { addFrom(it.target) }
        rawSharedTargets.forEach { addFrom(it) }
        addFrom(commonTarget)
        target.mixins.files.forEach { if (it.name.isNotBlank()) names.add(it.name) }
        return names.toList()
    }
}

abstract class FabricVersionTargetSpec @Inject constructor(
    val target: FabricTarget,
) {
    abstract val loaderVersion: Property<String>
    abstract val fabricApi: Property<String>

    private val depActions = mutableListOf<Action<ClocheDependencyHandler>>()
    private val rawActions = mutableListOf<Action<FabricTarget>>()

    fun loaderVersion(version: String) = loaderVersion.set(version)
    fun loaderVersion(version: Provider<String>) = loaderVersion.set(version)

    fun fabricApi(version: String) = fabricApi.set(version)
    fun fabricApi(version: Provider<String>) = fabricApi.set(version)

    fun dependencies(action: Action<ClocheDependencyHandler>) {
        depActions.add(action)
    }

    /** Direct escape hatch to the underlying Cloche [FabricTarget]. */
    fun cloche(action: Action<FabricTarget>) {
        rawActions.add(action)
    }

    internal fun applyTo(target: FabricTarget) {
        if (loaderVersion.isPresent) {
            target.loaderVersion.set(loaderVersion)
        }
        if (fabricApi.isPresent) {
            target.dependencies {
                modLocalImplementation.add(
                    fabricApi.zip(target.minecraftVersion) { api, mc ->
                        dependencyFactory.create("net.fabricmc.fabric-api", "fabric-api", "$api+$mc")
                    },
                )
            }
        }
        depActions.forEach { target.dependencies(it) }
        rawActions.forEach { it.execute(target) }
    }
}

abstract class NeoforgeVersionTargetSpec @Inject constructor(
    val target: NeoforgeTarget,
) {
    abstract val loaderVersion: Property<String>

    private val depActions = mutableListOf<Action<ClocheDependencyHandler>>()
    private val rawActions = mutableListOf<Action<NeoforgeTarget>>()

    fun loaderVersion(version: String) = loaderVersion.set(version)
    fun loaderVersion(version: Provider<String>) = loaderVersion.set(version)

    fun dependencies(action: Action<ClocheDependencyHandler>) {
        depActions.add(action)
    }

    /** Direct escape hatch to the underlying Cloche [NeoforgeTarget]. */
    fun cloche(action: Action<NeoforgeTarget>) {
        rawActions.add(action)
    }

    internal fun applyTo(target: NeoforgeTarget) {
        if (loaderVersion.isPresent) {
            target.loaderVersion.set(loaderVersion)
        }
        depActions.forEach { target.dependencies(it) }
        rawActions.forEach { it.execute(target) }
    }
}
