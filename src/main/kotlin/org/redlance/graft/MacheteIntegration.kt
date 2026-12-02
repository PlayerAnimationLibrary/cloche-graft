package org.redlance.graft

import io.github.p03w.machete.tasks.OptimizeJarsTask
import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskProvider
import org.gradle.kotlin.dsl.register

/**
 * Isolated helper loaded only when `org.redlance.dima_dencep.gradle.machete` is applied,
 * so Machete remains strictly optional at runtime (including in Groovy Gradle builds).
 */
internal object MacheteIntegration {
    const val PLUGIN_ID = "org.redlance.dima_dencep.gradle.machete"

    fun registerOptimizeTask(
        project: Project,
        taskName: String,
        inputJar: Provider<RegularFile>,
        outputJar: Provider<RegularFile>,
        configure: Action<Task>?,
    ): TaskProvider<OptimizeJarsTask> {
        return project.tasks.register<OptimizeJarsTask>(taskName) {
            input.set(inputJar)
            output.set(outputJar)

            sourceFileStriping.enabled.set(true)
            lvtStriping.enabled.set(true)
            png.compressionLevel.set(9)
            png.compressorIterations.set(32)
            png.enabled.set(false)

            configure?.execute(this)
        }
    }
}
