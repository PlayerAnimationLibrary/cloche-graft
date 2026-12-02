package org.redlance.graft

import com.github.jengelman.gradle.plugins.shadow.ShadowExtension
import com.github.jengelman.gradle.plugins.shadow.ShadowPlugin
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import earth.terrarium.cloche.ClocheExtension
import earth.terrarium.cloche.ClochePlugin
import earth.terrarium.cloche.cloche
import net.msrandom.minecraftcodev.accesswidener.AccessWiden
import net.msrandom.minecraftcodev.fabric.task.MergeAccessWideners
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.DuplicatesStrategy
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
