package org.redlance.graft

import com.github.jengelman.gradle.plugins.shadow.ShadowExtension
import com.github.jengelman.gradle.plugins.shadow.ShadowPlugin
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import earth.terrarium.cloche.ClocheExtension
import earth.terrarium.cloche.ClochePlugin
import earth.terrarium.cloche.api.target.FabricTarget
import earth.terrarium.cloche.cloche
import net.msrandom.minecraftcodev.accesswidener.AccessWiden
import net.msrandom.minecraftcodev.fabric.task.MergeAccessWideners
import net.msrandom.minecraftcodev.runs.extractNativesTaskName
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.SourceSet
import org.gradle.kotlin.dsl.apply
import org.gradle.kotlin.dsl.create
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.withType
import org.gradle.language.jvm.tasks.ProcessResources
import org.gradle.plugins.ide.idea.IdeaPlugin

class GraftPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        // Cloche expects IdeaPlugin on rootProject when configuring targets
        project.rootProject.pluginManager.apply(IdeaPlugin::class.java)

        project.pluginManager.apply(ClochePlugin::class.java)
        project.pluginManager.apply(ShadowPlugin::class.java)

        val clocheExt = project.extensions.getByType<ClocheExtension>()
        val extension = project.extensions.create<GraftExtension>("graft", project, clocheExt)

        // Add standard Cloche repositories
        project.repositories.apply {
            cloche.librariesMinecraft()
            cloche {
                main()
                mavenFabric()
                mavenNeoforgedMeta()
                mavenNeoforged()
            }
            mavenCentral()
        }

        // Sync modId to cloche.metadata
        clocheExt.metadata.modId.convention(extension.modId)

        project.afterEvaluate {
            // Auto-discover *.mixins.json files in every layer's resources/ dir (runs before VersionSpec.wireExpand)
            if (extension.autoDiscoverMixins.get()) {
                extension.discoverMixins()
            }

            // Stage any .classtweaker files as .ct copies so Cloche's minecraft-codev accepts them seamlessly
            clocheExt.targets.forEach { target ->
                GraftClassTweakerSupport.stageClasstweakerFiles(project, target.accessWideners)

                // Cloche puts loader/MC dependencies (fabric-loader, neoforge, minecraftLibraries, clientExtra)
                // on the leaf sourceSet's `api`/`implementation`, which `registerFeature` wires into published
                // `apiElements`/`runtimeElements`. Keep only the inherited common buckets on published variants.
                val ss = target.sourceSet
                val api = project.configurations.getByName(ss.apiConfigurationName)
                val impl = project.configurations.getByName(ss.implementationConfigurationName)
                val libsName = ss.getTaskName(null, "minecraftLibraries")
                val commonApiBuckets = api.extendsFrom.filterNot { it.name.equals(libsName, ignoreCase = true) }
                val commonImplBuckets = impl.extendsFrom.filterNot { it == api }

                project.configurations.named(ss.apiElementsConfigurationName) {
                    setExtendsFrom(extendsFrom.filterNot { it == api } + commonApiBuckets)
                }
                project.configurations.named(ss.runtimeElementsConfigurationName) {
                    setExtendsFrom(extendsFrom.filterNot { it == api || it == impl } + commonApiBuckets + commonImplBuckets)
                }

                // `minecraft-codev-fabric` wraps `OutputListings.flatten()` in `provider { ... }.flatMap { ... }`,
                // resolving `runtimeClasspath` (`StripIncludes`) during task-graph construction before sibling
                // project JARs (e.g. `:core`) are built. Defer `PrepareRun.properties` to execution time.
                if (target is FabricTarget) {
                    val writeRemap = tasks.named(ss.getTaskName("write", "remapClasspath"))
                    val extractNatives = tasks.named(ss.extractNativesTaskName)
                    target.runs {
                        val slots = listOf(
                            client to true,
                            server to false,
                            data to false,
                            clientData to false,
                            test to false,
                            clientTest to true,
                        )
                        for ((slot, hasNatives) in slots) {
                            val run = slot.value.orNull ?: continue
                            val props = run.properties
                            run.prepareTask.configure {
                                dependsOn(writeRemap, files(run.sourceSet.map(SourceSet::getRuntimeClasspath)))
                                if (hasNatives) dependsOn(extractNatives)
                                properties.set(providers.provider { props.get() })
                            }
                        }
                    }
                }
            }
            extension.allCommonTargets().forEach { commonTarget ->
                GraftClassTweakerSupport.stageClasstweakerFiles(project, commonTarget.accessWideners)
            }

            if (extension.staticMetadata.get()) {
                tasks.matching {
                    it.name.startsWith("generate") && (it.name.endsWith("ModJson") || it.name.endsWith("ModsToml"))
                }.configureEach {
                    enabled = false
                }
                tasks.withType<ProcessResources>().configureEach {
                    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
                }
            }

            if (extension.interfaceInjection.get()) {
                tasks.withType<AccessWiden>().configureEach {
                    inputs.property("graft.interfaceInjectionVersion", 2)
                    doLast {
                        GraftClassTweakerSupport.applyToAccessWidenTask(this as AccessWiden)
                    }
                }
                tasks.withType<MergeAccessWideners>().configureEach {
                    inputs.property("graft.classTweakerPreserveVersion", 1)
                    doLast {
                        GraftClassTweakerSupport.applyToMergeAccessWidenersTask(this as MergeAccessWideners)
                    }
                }
            }

            if (extension.disableDefaultShadowJar.get()) {
                tasks.named<ShadowJar>("shadowJar") {
                    enabled = false
                }
                extensions.findByType(ShadowExtension::class.java)?.apply {
                    addShadowVariantIntoJavaComponent.set(false)
                }
            }
        }
    }
}
