package org.redlance.graft

import org.gradle.api.Project
import org.gradle.api.artifacts.ModuleDependency
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.artifacts.dsl.DependencyHandler
import org.gradle.api.tasks.SourceSet
import org.gradle.kotlin.dsl.exclude
import org.gradle.kotlin.dsl.project

/**
 * Excludes standard Minecraft-provided libraries whose versions often conflict
 * with NeoForge's strict `net.neoforged:minecraft-dependencies` constraints.
 */
fun ModuleDependency.excludeMinecraftLibs() {
    exclude(group = "org.slf4j")
    exclude(group = "it.unimi.dsi", module = "fastutil")
    exclude(group = "io.netty")
    exclude(group = "com.google.code.gson")
    exclude(group = "com.google.guava")
    exclude(group = "org.joml")
}

/**
 * Selects the loader- and version-agnostic `libraryElements` variant published by a Graft `vanillaLibrary` project.
 */
fun ProjectDependency.asGraftLibrary(groupOverride: String? = null): ProjectDependency {
    capabilities {
        val g = groupOverride ?: group ?: error("Project dependency '$path' has no group; pass groupOverride")
        requireCapability("$g:$name-lib")
    }
    return this
}

/**
 * Creates a dependency on a Graft `vanillaLibrary` project by path (e.g. `graftLibrary(":emotesMc")`).
 */
fun DependencyHandler.graftLibrary(project: Project, path: String): ProjectDependency {
    val target = project.project(path)
    return project(path).also { dep ->
        dep.capabilities {
            requireCapability("${target.group}:${target.name}-lib")
        }
    }
}

/**
 * Configures a Gradle [SourceSet] to read strictly from `<path>/java` and `<path>/resources`.
 */
fun SourceSet.useDir(path: String) {
    java.setSrcDirs(listOf("$path/java"))
    resources.setSrcDirs(listOf("$path/resources"))
}
