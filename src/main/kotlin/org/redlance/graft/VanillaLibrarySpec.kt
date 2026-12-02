package org.redlance.graft

import earth.terrarium.cloche.ClocheExtension
import earth.terrarium.cloche.api.target.FabricTarget
import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.artifacts.ModuleDependency
import org.gradle.api.artifacts.dsl.DependencyHandler
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.provider.Property
import org.gradle.api.tasks.bundling.Jar
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.withType
import javax.inject.Inject

/**
 * Configures a Minecraft-vanilla library module (such as `:emotesMc`) using Cloche's single-target Fabric mode,
 * while exposing a clean loader- and MC-version-agnostic `libraryElements` variant without `fabric-loader`.
 */
abstract class VanillaLibrarySpec @Inject constructor(
    private val project: Project,
    private val cloche: ClocheExtension,
) {
    abstract val modId: Property<String>
    abstract val minecraftVersion: Property<String>
    abstract val fabricLoaderVersion: Property<String>
    abstract val withSourcesJar: Property<Boolean>
    abstract val gameLibraryManifest: Property<Boolean>
    abstract val capabilitySuffix: Property<String>

    private val libraryApiActions = mutableListOf<Action<DependencyHandler>>()
    private val fabricActions = mutableListOf<Action<FabricTarget>>()

    init {
        modId.convention(project.name.lowercase())
        withSourcesJar.convention(true)
        gameLibraryManifest.convention(true)
        capabilitySuffix.convention("lib")
    }

    /**
     * Declares API dependencies exposed both to the module's compilation and to its clean `libraryElements` variant
     * (without leaking `fabric-loader`).
     */
    fun apiDependencies(action: Action<DependencyHandler>) {
        libraryApiActions.add(action)
    }

    /**
     * Additional customization of the underlying Cloche `FabricTarget`.
     */
    fun fabric(action: Action<FabricTarget>) {
        fabricActions.add(action)
    }

    internal fun apply() {
        cloche.metadata {
            modId.set(this@VanillaLibrarySpec.modId)
        }

        val libraryApi = project.configurations.dependencyScope("libraryApi").get()

        cloche.singleTarget {
            fabric {
                minecraftVersion.set(this@VanillaLibrarySpec.minecraftVersion)
                loaderVersion.set(this@VanillaLibrarySpec.fabricLoaderVersion)
                if (withSourcesJar.get()) {
                    withSourcesJar()
                }
                fabricActions.forEach { it.execute(this) }
            }
        }

        project.configurations.named("api") {
            extendsFrom(libraryApi)
        }

        // Allow callers to add dependencies directly to `libraryApi` via `apiDependencies { ... }`
        val scopedHandler = object : DependencyHandler by project.dependencies {
            override fun add(configurationName: String, dependencyNotation: Any): org.gradle.api.artifacts.Dependency? {
                val targetConfig = if (configurationName == "api") libraryApi.name else configurationName
                return project.dependencies.add(targetConfig, dependencyNotation)
            }

            override fun add(
                configurationName: String,
                dependencyNotation: Any,
                configureClosure: groovy.lang.Closure<*>,
            ): org.gradle.api.artifacts.Dependency? {
                val targetConfig = if (configurationName == "api") libraryApi.name else configurationName
                return project.dependencies.add(targetConfig, dependencyNotation, configureClosure)
            }
        }
        libraryApiActions.forEach { it.execute(scopedHandler) }

        // Disable fabric.mod.json generation for pure libraries
        project.tasks.matching { it.name.startsWith("generate") && it.name.endsWith("ModJson") }.configureEach {
            enabled = false
        }

        if (gameLibraryManifest.get()) {
            project.tasks.withType<Jar>().configureEach {
                manifest {
                    attributes(mapOf("FMLModType" to "GAMELIBRARY"))
                }
            }
        }

        val suffix = capabilitySuffix.get()
        project.configurations.consumable("libraryElements") {
            extendsFrom(libraryApi)
            attributes {
                attribute(Category.CATEGORY_ATTRIBUTE, project.objects.named(Category.LIBRARY))
                attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, project.objects.named(LibraryElements.JAR))
            }
            outgoing {
                artifact(project.tasks.named("jar"))
                capability(project.provider { "${project.group}:${project.name}-$suffix:${project.version}" })
            }
        }
    }

    /** Convenience helper to add an `api` dependency to the clean library variant. */
    fun api(notation: Any, configure: Action<ModuleDependency>? = null) {
        libraryApiActions.add {
            val dep = add("api", notation)
            if (configure != null && dep is ModuleDependency) {
                configure.execute(dep)
            }
        }
    }

    /** Convenience helper to add a `compileOnly` dependency (e.g. `org.jetbrains:annotations`). */
    fun compileOnly(notation: Any, configure: Action<ModuleDependency>? = null) {
        libraryApiActions.add {
            val dep = add("compileOnly", notation)
            if (configure != null && dep is ModuleDependency) {
                configure.execute(dep)
            }
        }
    }
}
