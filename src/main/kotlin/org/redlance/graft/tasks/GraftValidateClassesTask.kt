package org.redlance.graft.tasks

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.peanuuutz.tomlkt.Toml
import net.peanuuutz.tomlkt.TomlArray
import net.peanuuutz.tomlkt.TomlLiteral
import net.peanuuutz.tomlkt.TomlTable
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.IincInsnNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MultiANewArrayInsnNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import java.io.File
import java.util.zip.ZipFile

enum class ConflictMode {
    ERROR,
    WARN,
    IGNORE,
}

/**
 * Validates that duplicate `.class` files coming from multiple Cloche targets (especially across
 * different Minecraft versions) are structurally and binary-compatible before merging into one JAR.
 */
@CacheableTask
abstract class GraftValidateClassesTask : DefaultTask() {
    /** Map of target label (e.g. `26.2:fabric`) -> target JAR file. */
    @get:Internal
    abstract val targetJars: MapProperty<String, File>

    /** Tracked input JAR files corresponding to [targetJars] values for up-to-date checks and task dependencies. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val inputJarFiles: ConfigurableFileCollection

    /** Tracked target labels corresponding to [targetJars] keys. */
    @get:Input
    abstract val targetNames: ListProperty<String>

    /** Map of target label -> loader name (`"fabric"`, `"neoforge"`, etc.). */
    @get:Input
    abstract val targetLoaders: MapProperty<String, String>

    /** Map of target label -> Minecraft version (e.g. `"26.2"`, `"26.3"`). */
    @get:Input
    abstract val targetMcVersions: MapProperty<String, String>

    @get:Input
    abstract val conflictMode: Property<ConflictMode>

    /** Validation mode for version-specific / conflicting `*.mixins.json` configs. */
    @get:Input
    abstract val mixinConflictMode: Property<ConflictMode>

    /** Ant-style or prefix class patterns (using `/` separators) excluded from conflict validation. */
    @get:Input
    abstract val ignorePatterns: ListProperty<String>

    /** Mixin config filenames (e.g. `mod-26_2.mixins.json`) excluded from mixin validation. */
    @get:Input
    abstract val ignoreMixinConfigs: ListProperty<String>

    /** Whether Graft generates an automatic `IMixinConfigPlugin` (relaxes missing `"plugin"` check). */
    @get:Input
    abstract val autoMixinPlugin: Property<Boolean>

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    init {
        conflictMode.convention(ConflictMode.ERROR)
        mixinConflictMode.convention(ConflictMode.ERROR)
        ignorePatterns.convention(emptyList())
        ignoreMixinConfigs.convention(emptyList())
        autoMixinPlugin.convention(false)
        targetLoaders.convention(emptyMap())
        targetMcVersions.convention(emptyMap())
    }

    @TaskAction
    fun validate() {
        val classMode = conflictMode.get()
        val mixinMode = mixinConflictMode.get()
        val report = reportFile.get().asFile
        report.parentFile.mkdirs()

        val jars = targetJars.get()
        val ignores = ignorePatterns.get().map(::compileGlob)

        val classConflicts = if (classMode == ConflictMode.IGNORE) {
            emptyList()
        } else {
            validateTargetJars(jars, ignores)
        }

        val mixinIssues = if (mixinMode == ConflictMode.IGNORE) {
            emptyList()
        } else {
            validateMixinConfigs(
                jars = jars,
                loaders = targetLoaders.get(),
                mcVersions = targetMcVersions.get(),
                ignoreConfigs = ignoreMixinConfigs.get().toSet(),
                autoMixinPlugin = autoMixinPlugin.get(),
            )
        }

        val classReport = if (classConflicts.isEmpty()) {
            null
        } else {
            buildString {
                appendLine("Detected ${classConflicts.size} incompatible duplicate class(es) across combined targets:")
                for (conflict in classConflicts) {
                    appendLine("  - ${conflict.classPath} (${conflict.firstTarget} vs ${conflict.secondTarget}):")
                    for (reason in conflict.differences.take(6)) {
                        appendLine("      * $reason")
                    }
                    if (conflict.differences.size > 6) {
                        appendLine("      * ... and ${conflict.differences.size - 6} more difference(s)")
                    }
                }
            }
        }

        val mixinReport = if (mixinIssues.isEmpty()) {
            null
        } else {
            buildString {
                appendLine("Detected ${mixinIssues.size} mixin configuration issue(s) across combined targets:")
                for (issue in mixinIssues) {
                    appendLine("  - $issue")
                }
            }
        }

        if (classReport == null && mixinReport == null) {
            report.writeText(
                "OK: checked ${jars.size} targets (${jars.keys.joinToString()}), " +
                    "0 incompatible class conflicts, 0 mixin config issues.\n"
            )
            return
        }

        val combinedReport = listOfNotNull(classReport, mixinReport).joinToString("\n")
        report.writeText(combinedReport)

        val fatalErrors = mutableListOf<String>()
        if (classReport != null) {
            when (classMode) {
                ConflictMode.ERROR -> fatalErrors.add(
                    "$classReport\nMove version- or loader-specific code behind an SPI/compat interface, " +
                        "or adjust `classConflictCheck` / `ignoreClassConflicts(...)`."
                )
                ConflictMode.WARN -> logger.warn(classReport)
                ConflictMode.IGNORE -> Unit
            }
        }
        if (mixinReport != null) {
            when (mixinMode) {
                ConflictMode.ERROR -> fatalErrors.add(
                    "$mixinReport\nAdd an IMixinConfigPlugin via \"plugin\" in version-specific *.mixins.json files, " +
                        "or adjust `mixinConflictCheck` / `ignoreMixinConfigs(...)`."
                )
                ConflictMode.WARN -> logger.warn(mixinReport)
                ConflictMode.IGNORE -> Unit
            }
        }
        if (fatalErrors.isNotEmpty()) {
            throw GradleException(fatalErrors.joinToString("\n\n"))
        }
    }

    internal data class ClassConflict(
        val classPath: String,
        val firstTarget: String,
        val secondTarget: String,
        val differences: List<String>,
    )

    internal data class ClassFingerprint(
        val header: String,
        val fields: Map<String, String>,
        val methods: Map<String, List<String>>,
    )

    internal companion object {
        private val toml = Toml { ignoreUnknownKeys = true }

        fun validateMixinConfigs(
            jars: Map<String, File>,
            loaders: Map<String, String>,
            mcVersions: Map<String, String>,
            ignoreConfigs: Set<String> = emptySet(),
            autoMixinPlugin: Boolean = false,
        ): List<String> {
            val issues = mutableListOf<String>()

            // targetName -> referenced mixin config filenames
            val referencedByTarget = linkedMapOf<String, LinkedHashSet<String>>()
            // configName -> (firstTarget, parsedJson)
            val seenConfigJson = linkedMapOf<String, Pair<String, JsonElement>>()
            // configName -> whether a non-blank "plugin" is declared
            val configHasPlugin = linkedMapOf<String, Boolean>()

            for ((targetName, jarFile) in jars) {
                if (!jarFile.isFile) continue
                val loader = loaders[targetName]
                val refs = linkedSetOf<String>()

                ZipFile(jarFile).use { zip ->
                    if (loader == null || loader == "fabric") {
                        zip.getEntry("fabric.mod.json")?.let { entry ->
                            val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                            val obj = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                            obj?.get("mixins")?.jsonArray?.forEach { el ->
                                val name = when (el) {
                                    is JsonPrimitive -> el.content
                                    is JsonObject -> el["config"]?.jsonPrimitive?.content
                                    else -> null
                                }
                                if (!name.isNullOrBlank()) refs.add(name)
                            }
                        }
                    }
                    if (loader == null || loader == "neoforge") {
                        zip.getEntry("META-INF/neoforge.mods.toml")?.let { entry ->
                            val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                            val table = runCatching { toml.parseToTomlTable(text) }.getOrNull()
                            (table?.get("mixins") as? TomlArray)?.forEach { el ->
                                val name = ((el as? TomlTable)?.get("config") as? TomlLiteral)?.content
                                if (!name.isNullOrBlank()) refs.add(name)
                            }
                        }
                    }

                    for (cfg in refs) {
                        if (cfg in ignoreConfigs) continue
                        val cfgEntry = zip.getEntry(cfg) ?: continue
                        val cfgText = zip.getInputStream(cfgEntry).bufferedReader().use { it.readText() }
                        val parsed = runCatching { Json.parseToJsonElement(cfgText) }.getOrNull() ?: continue

                        val pluginStr = (parsed as? JsonObject)?.get("plugin")?.let {
                            (it as? JsonPrimitive)?.content
                        }
                        if (!pluginStr.isNullOrBlank()) {
                            configHasPlugin[cfg] = true
                        } else {
                            configHasPlugin.putIfAbsent(cfg, false)
                        }

                        val existing = seenConfigJson[cfg]
                        if (existing == null) {
                            seenConfigJson[cfg] = targetName to parsed
                        } else if (existing.second != parsed) {
                            issues.add(
                                "Mixin config '$cfg' differs between [${existing.first}] and [$targetName]. " +
                                    "Split version- or loader-specific mixins into separate *.mixins.json files."
                            )
                        }
                    }
                }
                referencedByTarget[targetName] = refs
            }

            // Per loader, check if any mixin config is only present in a subset of MC versions without a "plugin"
            val targetsByLoader = jars.keys.groupBy { loaders[it] ?: "unknown" }
            for ((loader, loaderTargets) in targetsByLoader) {
                val versionsInLoader = loaderTargets.mapNotNull { mcVersions[it] }.toCollection(linkedSetOf())
                if (versionsInLoader.size < 2) continue

                val versionsByConfig = linkedMapOf<String, LinkedHashSet<String>>()
                for (targetName in loaderTargets) {
                    val ver = mcVersions[targetName] ?: continue
                    for (cfg in referencedByTarget[targetName].orEmpty()) {
                        if (cfg in ignoreConfigs) continue
                        versionsByConfig.computeIfAbsent(cfg) { linkedSetOf() }.add(ver)
                    }
                }

                for ((cfg, presentVersions) in versionsByConfig) {
                    val missingVersions = versionsInLoader - presentVersions
                    if (missingVersions.isNotEmpty() && !autoMixinPlugin && configHasPlugin[cfg] != true) {
                        issues.add(
                            "Version-specific mixin config '$cfg' ($loader: present in [${presentVersions.joinToString()}], " +
                                "missing in [${missingVersions.joinToString()}]) has no \"plugin\" (IMixinConfigPlugin) " +
                                "to guard it at runtime."
                        )
                    }
                }
            }

            return issues
        }

        fun validateTargetJars(
            jars: Map<String, File>,
            ignoreRegexes: List<Regex> = emptyList(),
        ): List<ClassConflict> {
            val seen = linkedMapOf<String, Pair<String, ClassFingerprint>>()
            val conflicts = mutableListOf<ClassConflict>()

            for ((targetName, jarFile) in jars) {
                if (!jarFile.isFile) continue
                ZipFile(jarFile).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.isDirectory || !entry.name.endsWith(".class")) continue
                        if (entry.name == "module-info.class" || entry.name.startsWith("META-INF/")) continue
                        if (ignoreRegexes.any { it.matches(entry.name) }) continue

                        val bytes = zip.getInputStream(entry).use { it.readBytes() }
                        val fp = fingerprint(bytes)

                        val existing = seen[entry.name]
                        if (existing == null) {
                            seen[entry.name] = targetName to fp
                        } else if (existing.second != fp) {
                            val diffs = diffFingerprints(existing.first, existing.second, targetName, fp)
                            if (diffs.isNotEmpty()) {
                                conflicts.add(ClassConflict(entry.name, existing.first, targetName, diffs))
                            }
                        }
                    }
                }
            }
            return conflicts
        }

        fun fingerprint(classBytes: ByteArray): ClassFingerprint {
            val node = ClassNode()
            ClassReader(classBytes).accept(node, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)

            val header = "${node.access}|${node.name}|${node.superName}|${node.interfaces.sorted().joinToString(",")}"
            val fields = node.fields.associate { f ->
                "${f.name}:${f.desc}" to "${f.access}|${f.value}"
            }.toSortedMap()

            val methods = node.methods.associate { m ->
                "${m.name}${m.desc}" to buildList {
                    add("META:${m.access}|${m.exceptions.sorted().joinToString(",")}")
                    var insn: AbstractInsnNode? = m.instructions.first
                    while (insn != null) {
                        describeInsn(insn)?.let(::add)
                        insn = insn.next
                    }
                }
            }.toSortedMap()

            return ClassFingerprint(header, fields, methods)
        }

        private fun describeInsn(insn: AbstractInsnNode): String? = when (insn) {
            is InsnNode -> "I:${insn.opcode}"
            is IntInsnNode -> "INT:${insn.opcode}:${insn.operand}"
            is VarInsnNode -> "VAR:${insn.opcode}:${insn.`var`}"
            is TypeInsnNode -> "TYPE:${insn.opcode}:${insn.desc}"
            is FieldInsnNode -> "FIELD:${insn.opcode}:${insn.owner}.${insn.name}:${insn.desc}"
            is MethodInsnNode -> "METHOD:${insn.opcode}:${insn.owner}.${insn.name}${insn.desc}:${insn.itf}"
            is InvokeDynamicInsnNode -> "INDY:${insn.name}${insn.desc}:${insn.bsm.owner}.${insn.bsm.name}"
            is LdcInsnNode -> "LDC:${insn.cst}"
            is IincInsnNode -> "IINC:${insn.`var`}:${insn.incr}"
            is MultiANewArrayInsnNode -> "MANEW:${insn.desc}:${insn.dims}"
            else -> if (insn.opcode >= 0) "OP:${insn.opcode}" else null
        }

        private fun diffFingerprints(
            t1: String,
            f1: ClassFingerprint,
            t2: String,
            f2: ClassFingerprint,
        ): List<String> {
            val diffs = mutableListOf<String>()
            if (f1.header != f2.header) {
                diffs.add("class header differs: [$t1] ${f1.header} vs [$t2] ${f2.header}")
            }
            for (k in (f1.fields.keys + f2.fields.keys).sorted()) {
                val a = f1.fields[k]
                val b = f2.fields[k]
                if (a != b) {
                    diffs.add("field $k differs: [$t1] $a vs [$t2] $b")
                }
            }
            for (k in (f1.methods.keys + f2.methods.keys).sorted()) {
                val a = f1.methods[k]
                val b = f2.methods[k]
                if (a != b) {
                    if (a == null) {
                        diffs.add("method $k only present in [$t2]")
                    } else if (b == null) {
                        diffs.add("method $k only present in [$t1]")
                    } else {
                        val firstIdx = a.zip(b).indexOfFirst { (x, y) -> x != y }
                        val detail = if (firstIdx >= 0) {
                            "at insn #$firstIdx: [$t1] ${a[firstIdx]} vs [$t2] ${b[firstIdx]}"
                        } else {
                            "length differs (${a.size} vs ${b.size})"
                        }
                        diffs.add("method $k differs ($detail)")
                    }
                }
            }
            return diffs
        }

        private fun compileGlob(pattern: String): Regex {
            val normalized = pattern.replace('.', '/').removeSuffix(".class")
            val escaped = buildString {
                var i = 0
                while (i < normalized.length) {
                    when {
                        normalized.startsWith("**", i) -> {
                            append(".*")
                            i += 2
                        }
                        normalized[i] == '*' -> {
                            append("[^/]*")
                            i++
                        }
                        else -> {
                            append(Regex.escape(normalized[i].toString()))
                            i++
                        }
                    }
                }
                append("(\\.class)?")
            }
            return Regex("^$escaped$")
        }
    }
}
