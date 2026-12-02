package org.redlance.graft

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.fabricmc.classtweaker.api.ClassTweaker
import net.fabricmc.classtweaker.api.ClassTweakerReader
import net.fabricmc.classtweaker.api.ClassTweakerWriter
import net.fabricmc.classtweaker.api.visitor.AccessWidenerVisitor
import net.fabricmc.classtweaker.api.visitor.ClassTweakerVisitor
import net.msrandom.minecraftcodev.accesswidener.AccessWiden
import net.msrandom.minecraftcodev.fabric.task.MergeAccessWideners
import net.msrandom.minecraftcodev.forge.task.GenerateAccessTransformer
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.logging.Logger
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Adds native Fabric `net.fabricmc:class-tweaker` interface injection support onto Cloche's
 * `AccessWiden` transform pass and preserves `inject-interface` / `transitive-inject-interface`
 * directives through Cloche's `MergeAccessWideners` task.
 */
internal object GraftClassTweakerSupport {
    private val CLASS_TWEAKER_EXTENSIONS = setOf("ct", "accesswidener", "classtweaker")

    /**
     * Cloche's `minecraft-codev-access-widener` hardcodes `setOf("accesswidener", "ct")` and silently
     * ignores `.classtweaker` files. If any `.classtweaker` files are present in [files], stages `.ct`
     * copies in `build/graft/classtweaker/` and attaches them to [files] so all Cloche tasks
     * (`AccessWiden`, `MergeAccessWideners`, `GenerateAccessTransformer`) process them seamlessly.
     */
    fun stageClasstweakerFiles(project: Project, files: ConfigurableFileCollection) {
        val classtweakerFiles = files.files.filter { it.isFile && it.extension.equals("classtweaker", ignoreCase = true) }
        if (classtweakerFiles.isEmpty()) return

        val stageDir = project.layout.buildDirectory.dir("graft/classtweaker").get().asFile
        stageDir.mkdirs()
        val headerRegex = Regex("^(classTweaker|accessWidener)(\\s+v\\d+\\s+)official(\\b)", RegexOption.MULTILINE)
        for (src in classtweakerFiles) {
            val staged = File(stageDir, "${src.nameWithoutExtension}.ct")
            // Cloche's AccessWiden expects runtime namespace "named" even on unobfuscated MC 26.x
            // (MergeAccessWideners maps it back to "official" in the final JAR).
            val normalized = headerRegex.replaceFirst(src.readText(), "$1$2named$3")
            if (!staged.isFile || staged.readText() != normalized) {
                staged.writeText(normalized)
            }
            files.from(staged)
        }
    }

    fun applyToAccessWidenTask(task: AccessWiden) {
        val outputPath = task.outputFile.get().asFile.toPath()
        if (!Files.isRegularFile(outputPath)) return

        val tweaker = loadClassTweaker(
            files = task.accessWideners.files,
            namedSource = task.namedSource.getOrElse(false),
            logger = task.logger,
        )
        if (tweaker.targets.isEmpty()) return

        applyClassTweaker(outputPath, tweaker)
    }

    fun applyToMergeAccessWidenersTask(task: MergeAccessWideners) {
        // Deduplicate staged .ct copies alongside their original .classtweaker files by nameWithoutExtension
        val allCt = task.input.files.filter { isClassTweakerFile(it) }
        val deduped = linkedMapOf<String, File>()
        for (f in allCt) {
            // Prefer original .classtweaker/.ct/.accesswidener over staged copy
            if (f.extension.equals("classtweaker", ignoreCase = true) || f.nameWithoutExtension !in deduped) {
                deduped[f.nameWithoutExtension] = f
            }
        }
        val ctFiles = deduped.values.toList()
        if (ctFiles.isEmpty()) return

        val outputFile = task.output.get().asFile
        rewriteMergedClassTweaker(
            inputFiles = ctFiles,
            outputFile = outputFile,
            namedSource = task.namedSource.getOrElse(false),
        )
    }

    internal fun isClassTweakerFile(file: File): Boolean =
        file.isFile && file.extension.lowercase() in CLASS_TWEAKER_EXTENSIONS

    internal fun loadClassTweaker(
        files: Iterable<File>,
        namedSource: Boolean,
        logger: Logger? = null,
    ): ClassTweaker {
        val tweaker = ClassTweaker.newInstance()
        val visitor = if (namedSource) {
            mapNamespace(tweaker, source = "named", target = "official")
        } else {
            tweaker
        }

        // First load project's own .ct / .accesswidener / .classtweaker files (deduped against staged .ct copies)
        val projectCt = linkedMapOf<String, File>()
        for (file in files) {
            if (!isClassTweakerFile(file)) continue
            if (file.extension.equals("classtweaker", ignoreCase = true) || file.nameWithoutExtension !in projectCt) {
                projectCt[file.nameWithoutExtension] = file
            }
        }
        for (file in projectCt.values) {
            file.bufferedReader().use { reader ->
                ClassTweakerReader.create(visitor).read(reader)
            }
        }

        // Then load transitive directives from dependency JARs (fabric.mod.json accessWidener + loom:injected_interfaces)
        val transitiveVisitor = ClassTweakerVisitor.transitiveOnly(visitor)
        for (file in files) {
            if (!file.isFile || file.extension.lowercase() != "jar") continue
            runCatching {
                loadTransitiveFromJar(file, transitiveVisitor, tweaker)
            }.onFailure { err ->
                logger?.debug("Skipping transitive ClassTweaker scan for {}: {}", file.name, err.message)
            }
        }

        return tweaker
    }

    private fun loadTransitiveFromJar(
        jarFile: File,
        transitiveVisitor: ClassTweakerVisitor,
        directTweaker: ClassTweaker,
    ) {
        ZipFile(jarFile).use { zip ->
            val modJsonEntry = zip.getEntry("fabric.mod.json") ?: return
            val modJsonText = zip.getInputStream(modJsonEntry).bufferedReader().use { it.readText() }
            val modJson = Json.parseToJsonElement(modJsonText).jsonObject

            val awPath = modJson["accessWidener"]?.jsonPrimitive?.content
            if (!awPath.isNullOrBlank()) {
                zip.getEntry(awPath)?.let { awEntry ->
                    zip.getInputStream(awEntry).bufferedReader().use { reader ->
                        ClassTweakerReader.create(transitiveVisitor).read(reader)
                    }
                }
            }

            val custom = modJson["custom"] as? JsonObject
            val injectedObj = (custom?.get("loom:injected_interfaces") as? JsonObject)
                ?: (custom?.get("fabric-loom:injected_interfaces") as? JsonObject)
            if (injectedObj != null) {
                for ((owner, ifacesEl) in injectedObj) {
                    val ifaces = ifacesEl as? JsonArray ?: continue
                    for (ifaceEl in ifaces) {
                        val iface = (ifaceEl as? JsonPrimitive)?.content ?: continue
                        if (iface.isNotBlank()) {
                            directTweaker.visitInjectedInterface(owner, iface, true)
                        }
                    }
                }
            }
        }
    }

    /**
     * Applies Fabric's official [ClassTweaker.createClassVisitor] (access wideners, interface
     * injection, and enum extensions) to matching `.class` entries in [jarPath].
     * Writes to a sibling temporary file and atomically replaces [jarPath] so Cloche's hard-linked
     * cache entry is never mutated in place.
     */
    internal fun applyClassTweaker(jarPath: Path, tweaker: ClassTweaker): Boolean {
        val targets = tweaker.targets
        if (targets.isEmpty()) return false

        val tempPath = jarPath.resolveSibling("${jarPath.fileName}.graft-ct.tmp")
        var modifiedAny = false

        try {
            ZipFile(jarPath.toFile()).use { inputZip ->
                ZipOutputStream(Files.newOutputStream(tempPath)).use { out ->
                    val entries = inputZip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        val newEntry = ZipEntry(entry.name)
                        if (entry.time != -1L) newEntry.time = entry.time
                        out.putNextEntry(newEntry)

                        if (!entry.isDirectory) {
                            val bytes = inputZip.getInputStream(entry).use { it.readBytes() }
                            val internalName = if (entry.name.endsWith(".class")) {
                                entry.name.removeSuffix(".class")
                            } else {
                                null
                            }

                            if (internalName != null && internalName in targets) {
                                val reader = ClassReader(bytes)
                                val writer = ClassWriter(0)
                                val visitor = tweaker.createClassVisitor(Opcodes.ASM9, writer, null)
                                reader.accept(visitor, 0)
                                out.write(writer.toByteArray())
                                modifiedAny = true
                            } else {
                                out.write(bytes)
                            }
                        }

                        out.closeEntry()
                    }
                }
            }

            if (modifiedAny) {
                Files.move(tempPath, jarPath, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.deleteIfExists(tempPath)
            }
            return modifiedAny
        } catch (t: Throwable) {
            Files.deleteIfExists(tempPath)
            throw t
        }
    }

    internal fun applyInterfaceInjections(jarPath: Path, tweaker: ClassTweaker): Boolean =
        applyClassTweaker(jarPath, tweaker)

    internal fun rewriteMergedClassTweaker(
        inputFiles: Iterable<File>,
        outputFile: File,
        namedSource: Boolean,
    ) {
        val writer = ClassTweakerWriter.create(ClassTweaker.CT_V1)
        val visitor = if (namedSource) {
            mapNamespace(writer, source = "named", target = "official")
        } else {
            writer
        }
        val reader = ClassTweakerReader.create(visitor)
        for (file in inputFiles) {
            file.bufferedReader().use(reader::read)
        }
        outputFile.parentFile?.mkdirs()
        outputFile.writeText(writer.outputAsString)
    }

    /**
     * Full-fidelity namespace-mapping [ClassTweakerVisitor] that forwards ALL ClassTweaker directives
     * (access wideners, injected interfaces, and enum extensions), unlike Cloche's built-in mapper
     * which only forwards access wideners.
     */
    private fun mapNamespace(
        delegate: ClassTweakerVisitor,
        source: String,
        target: String,
    ): ClassTweakerVisitor = object : ClassTweakerVisitor {
        override fun visitHeader(namespace: String?) {
            delegate.visitHeader(if (namespace == source) target else namespace)
        }

        override fun visitAccessWidener(owner: String): AccessWidenerVisitor? {
            return delegate.visitAccessWidener(owner)
        }

        override fun visitInjectedInterface(owner: String, iface: String, transitive: Boolean) {
            delegate.visitInjectedInterface(owner, iface, transitive)
        }

        override fun visitEnumExtension(owner: String, addedConstant: String, transitive: Boolean) {
            delegate.visitEnumExtension(owner, addedConstant, transitive)
        }

        override fun visitLineNumber(lineNumber: Int) {
            delegate.visitLineNumber(lineNumber)
        }
    }
}
