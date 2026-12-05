package org.redlance.graft.tasks

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.peanuuutz.tomlkt.Toml
import net.peanuuutz.tomlkt.TomlArray
import net.peanuuutz.tomlkt.TomlElement
import net.peanuuutz.tomlkt.TomlLiteral
import net.peanuuutz.tomlkt.TomlTable
import net.peanuuutz.tomlkt.asTomlArray
import net.peanuuutz.tomlkt.asTomlTable
import net.peanuuutz.tomlkt.buildTomlArray
import net.peanuuutz.tomlkt.buildTomlTable
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.util.zip.ZipFile

/**
 * Smartly merges mod metadata, JiJ descriptors, SPI service files, Access Wideners,
 * and Access Transformers across multiple loader and/or Minecraft-version JARs.
 *
 * The resulting directory is overlaid into the combined `ShadowJar` so that all
 * merged metadata files are clean, deduplicated, and consistent.
 */
@CacheableTask
abstract class GraftMergeMetadataTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val fabricJars: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val neoforgeJars: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val bundleJars: ConfigurableFileCollection

    @get:Internal
    abstract val targetJars: MapProperty<String, File>

    @get:Input
    abstract val targetLoaders: MapProperty<String, String>

    @get:Input
    abstract val targetMcVersions: MapProperty<String, String>

    @get:Internal
    abstract val targetClasspathJars: MapProperty<String, List<File>>

    @get:Input
    abstract val autoMixinPlugin: Property<Boolean>

    @get:Input
    abstract val mergeMixinConfigs: Property<Boolean>

    @get:Input
    abstract val modId: Property<String>

    /** Overrides applied to `fabric.mod.json` `depends` map (e.g. `"minecraft" to ">=26.2 <=26.3"`). */
    @get:Input
    @get:Optional
    abstract val fabricDependsOverrides: MapProperty<String, String>

    /** Overrides applied to `META-INF/neoforge.mods.toml` `[[dependencies.<modId>]]` `versionRange` by dependency `modId`. */
    @get:Input
    @get:Optional
    abstract val neoforgeDependsOverrides: MapProperty<String, String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:OutputFile
    @get:Optional
    abstract val mixinReportFile: RegularFileProperty

    init {
        fabricDependsOverrides.convention(emptyMap())
        neoforgeDependsOverrides.convention(emptyMap())
        targetLoaders.convention(emptyMap())
        targetMcVersions.convention(emptyMap())
        autoMixinPlugin.convention(true)
        mergeMixinConfigs.convention(true)
    }

    @TaskAction
    fun merge() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()

        val fabricFiles = fabricJars.files.filter(File::isFile)
        val neoforgeFiles = neoforgeJars.files.filter(File::isFile)
        val bundleFiles = bundleJars.files.filter(File::isFile)
        val allFiles = fabricFiles + neoforgeFiles + bundleFiles

        val mixinResult = if ((autoMixinPlugin.get() || mergeMixinConfigs.get()) && targetJars.orNull?.isNotEmpty() == true) {
            val loaders = targetLoaders.get()
            val mcVersions = targetMcVersions.get()
            val classpaths = targetClasspathJars.orNull.orEmpty()
            val inputs = targetJars.get().map { (name, jar) ->
                GraftMixinMerger.TargetInput(
                    name = name,
                    loader = loaders[name] ?: "unknown",
                    mcVersion = mcVersions[name] ?: "unknown",
                    jarFile = jar,
                    classpathJars = classpaths[name].orEmpty(),
                )
            }
            GraftMixinMerger.process(
                targets = inputs,
                modId = modId.get(),
                autoMixinPlugin = autoMixinPlugin.get(),
                mergeMixinConfigs = mergeMixinConfigs.get(),
                outputDir = out,
                reportFile = mixinReportFile.orNull?.asFile,
                bundleJars = bundleFiles,
            )
        } else {
            null
        }

        mergeServiceFiles(allFiles, out)
        val awFileName = mergeAccessWideners(fabricFiles, modId.get(), out)
        val hasAt = mergeAccessTransformers(neoforgeFiles, out)
        mergeFabricModJsons(fabricFiles, awFileName, fabricDependsOverrides.get(), out, mixinResult?.fabricMixinConfigs)
        mergeNeoforgeModsTomls(neoforgeFiles, hasAt, modId.get(), neoforgeDependsOverrides.get(), out, mixinResult?.neoforgeMixinConfigs)
        mergeJarJarMetadata(neoforgeFiles, out)
    }

    internal companion object {
        private val prettyJson = Json { prettyPrint = true }
        private val toml = Toml { ignoreUnknownKeys = true }

        fun mergeServiceFiles(jars: List<File>, outputDir: File) {
            val services = linkedMapOf<String, LinkedHashSet<String>>()
            for (jar in jars) {
                ZipFile(jar).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.isDirectory || !entry.name.startsWith("META-INF/services/")) continue
                        val serviceName = entry.name.removePrefix("META-INF/services/")
                        if (serviceName.isBlank() || '/' in serviceName) continue

                        val lines = zip.getInputStream(entry).bufferedReader().useLines { seq ->
                            seq.map { it.substringBefore('#').trim() }
                                .filter(String::isNotEmpty)
                                .toList()
                        }
                        if (lines.isNotEmpty()) {
                            services.computeIfAbsent(serviceName) { linkedSetOf() }.addAll(lines)
                        }
                    }
                }
            }

            if (services.isEmpty()) return
            val servicesDir = File(outputDir, "META-INF/services").apply { mkdirs() }
            for ((name, impls) in services) {
                File(servicesDir, name).writeText(impls.joinToString("\n", postfix = "\n"))
            }
        }

        fun mergeAccessWideners(fabricJars: List<File>, modId: String, outputDir: File): String? {
            val candidateNames = linkedSetOf<String>()
            // Prefer the accessWidener path declared inside fabric.mod.json if present
            for (jar in fabricJars) {
                ZipFile(jar).use { zip ->
                    val modJson = zip.getEntry("fabric.mod.json") ?: return@use
                    val text = zip.getInputStream(modJson).bufferedReader().use { it.readText() }
                    val aw = runCatching {
                        Json.parseToJsonElement(text).jsonObject["accessWidener"]?.jsonPrimitive?.content
                    }.getOrNull()
                    if (!aw.isNullOrBlank()) candidateNames.add(aw)
                }
            }
            candidateNames.add("$modId.accessWidener")
            candidateNames.add("$modId.accesswidener")
            candidateNames.add("$modId.ct")

            var header: String? = null
            var detectedName: String? = null
            val rules = linkedSetOf<String>()

            for (jar in fabricJars) {
                ZipFile(jar).use { zip ->
                    val entry = candidateNames.firstNotNullOfOrNull { zip.getEntry(it) } ?: return@use
                    if (detectedName == null) detectedName = entry.name
                    zip.getInputStream(entry).bufferedReader().useLines { lines ->
                        for (raw in lines) {
                            val line = raw.trim()
                            if (line.isEmpty() || line.startsWith("#")) continue
                            if (line.startsWith("accessWidener") || line.startsWith("classTweaker")) {
                                if (header == null) header = line
                            } else {
                                rules.add(line)
                            }
                        }
                    }
                }
            }

            val finalName = detectedName ?: return null
            val content = buildString {
                header?.let { appendLine(it) }
                for (rule in rules) appendLine(rule)
            }
            val target = File(outputDir, finalName)
            target.parentFile?.mkdirs()
            target.writeText(content)
            return finalName
        }

        fun mergeAccessTransformers(neoforgeJars: List<File>, outputDir: File): Boolean {
            val rules = linkedSetOf<String>()
            for (jar in neoforgeJars) {
                ZipFile(jar).use { zip ->
                    val entry = zip.getEntry("META-INF/accesstransformer.cfg") ?: return@use
                    zip.getInputStream(entry).bufferedReader().useLines { lines ->
                        for (raw in lines) {
                            val line = raw.trim()
                            if (line.isNotEmpty() && !line.startsWith("#")) {
                                rules.add(line)
                            }
                        }
                    }
                }
            }
            if (rules.isEmpty()) return false
            val target = File(outputDir, "META-INF/accesstransformer.cfg")
            target.parentFile.mkdirs()
            target.writeText(rules.joinToString("\n", postfix = "\n"))
            return true
        }

        fun mergeFabricModJsons(
            fabricJars: List<File>,
            accessWidenerFile: String?,
            dependsOverrides: Map<String, String>,
            outputDir: File,
            mixinConfigsOverride: List<String>? = null,
        ) {
            val parsed = fabricJars.mapNotNull { jar ->
                ZipFile(jar).use { zip ->
                    val entry = zip.getEntry("fabric.mod.json") ?: return@use null
                    val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                    Json.parseToJsonElement(text).jsonObject
                }
            }
            if (parsed.isEmpty()) return

            val base = parsed.first().toMutableMap()

            if (mixinConfigsOverride != null) {
                if (mixinConfigsOverride.isNotEmpty()) {
                    base["mixins"] = JsonArray(mixinConfigsOverride.map(::JsonPrimitive))
                } else {
                    base.remove("mixins")
                }
            } else {
                // Merge mixins deduplicated by config name
                val seenMixins = linkedMapOf<String, JsonElement>()
                for (obj in parsed) {
                    val mixins = obj["mixins"]?.jsonArray ?: continue
                    for (m in mixins) {
                        val key = when (m) {
                            is JsonPrimitive -> m.content
                            is JsonObject -> m["config"]?.jsonPrimitive?.content ?: m.toString()
                            else -> m.toString()
                        }
                        seenMixins.putIfAbsent(key, m)
                    }
                }
                if (seenMixins.isNotEmpty()) {
                    base["mixins"] = JsonArray(seenMixins.values.toList())
                }
            }

            // Merge JiJ jars deduplicated by file path
            val seenJars = linkedMapOf<String, JsonElement>()
            for (obj in parsed) {
                val jars = obj["jars"]?.jsonArray ?: continue
                for (j in jars) {
                    val key = (j as? JsonObject)?.get("file")?.jsonPrimitive?.content ?: j.toString()
                    seenJars.putIfAbsent(key, j)
                }
            }
            if (seenJars.isNotEmpty()) {
                base["jars"] = JsonArray(seenJars.values.toList())
            }

            // Merge entrypoints per key
            val entrypoints = linkedMapOf<String, LinkedHashSet<JsonElement>>()
            for (obj in parsed) {
                val epObj = obj["entrypoints"]?.jsonObject ?: continue
                for ((k, v) in epObj) {
                    val set = entrypoints.computeIfAbsent(k) { linkedSetOf() }
                    v.jsonArray.forEach { set.add(it) }
                }
            }
            if (entrypoints.isNotEmpty()) {
                base["entrypoints"] = JsonObject(entrypoints.mapValues { JsonArray(it.value.toList()) })
            }

            // Apply depends overrides
            if (dependsOverrides.isNotEmpty()) {
                val deps = (base["depends"]?.jsonObject ?: JsonObject(emptyMap())).toMutableMap()
                for ((k, v) in dependsOverrides) {
                    deps[k] = JsonPrimitive(v)
                }
                base["depends"] = JsonObject(deps)
            }

            if (accessWidenerFile != null) {
                base["accessWidener"] = JsonPrimitive(accessWidenerFile)
            }

            File(outputDir, "fabric.mod.json").writeText(
                prettyJson.encodeToString(JsonObject.serializer(), JsonObject(base)) + "\n"
            )
        }

        fun mergeNeoforgeModsTomls(
            neoforgeJars: List<File>,
            hasAccessTransformer: Boolean,
            modId: String,
            dependsOverrides: Map<String, String>,
            outputDir: File,
            mixinConfigsOverride: List<String>? = null,
        ) {
            val parsed = neoforgeJars.mapNotNull { jar ->
                ZipFile(jar).use { zip ->
                    val entry = zip.getEntry("META-INF/neoforge.mods.toml") ?: return@use null
                    val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                    toml.parseToTomlTable(text)
                }
            }
            if (parsed.isEmpty()) return

            val base = parsed.first()

            // Collect merged mixins
            val mixinConfigs = linkedSetOf<String>()
            if (mixinConfigsOverride != null) {
                mixinConfigs.addAll(mixinConfigsOverride)
            } else {
                for (table in parsed) {
                    val mixins = table["mixins"] as? TomlArray ?: continue
                    for (m in mixins) {
                        val cfg = ((m as? TomlTable)?.get("config") as? TomlLiteral)?.content ?: continue
                        mixinConfigs.add(cfg)
                    }
                }
            }

            // Collect merged accessTransformers
            val atFiles = linkedSetOf<String>()
            for (table in parsed) {
                val ats = table["accessTransformers"] as? TomlArray ?: continue
                for (a in ats) {
                    val file = ((a as? TomlTable)?.get("file") as? TomlLiteral)?.content ?: continue
                    atFiles.add(file)
                }
            }
            if (hasAccessTransformer) {
                atFiles.add("META-INF/accesstransformer.cfg")
            }

            val merged = buildTomlTable {
                for ((key, value) in base) {
                    when (key) {
                        "mixins" -> {
                            if (mixinConfigs.isNotEmpty()) {
                                element("mixins", buildTomlArray {
                                    for (cfg in mixinConfigs) {
                                        element(buildTomlTable { element("config", TomlLiteral(cfg)) })
                                    }
                                })
                            }
                        }
                        "accessTransformers" -> {
                            if (atFiles.isNotEmpty()) {
                                element("accessTransformers", buildTomlArray {
                                    for (file in atFiles) {
                                        element(buildTomlTable { element("file", TomlLiteral(file)) })
                                    }
                                })
                            }
                        }
                        "dependencies" -> {
                            if (dependsOverrides.isEmpty()) {
                                element(key, value)
                            } else {
                                val depRoot = value.asTomlTable()
                                element("dependencies", buildTomlTable {
                                    for ((depModKey, depListEl) in depRoot) {
                                        if (depModKey == modId && depListEl is TomlArray) {
                                            element(depModKey, buildTomlArray {
                                                for (depEntry in depListEl) {
                                                    val depTable = depEntry.asTomlTable()
                                                    val depId = (depTable["modId"] as? TomlLiteral)?.content
                                                    val override = depId?.let(dependsOverrides::get)
                                                    if (override != null) {
                                                        element(buildTomlTable {
                                                            for ((dk, dv) in depTable) {
                                                                if (dk == "versionRange") {
                                                                    element(dk, TomlLiteral(override))
                                                                } else {
                                                                    element(dk, dv)
                                                                }
                                                            }
                                                        })
                                                    } else {
                                                        element(depEntry)
                                                    }
                                                }
                                            })
                                        } else {
                                            element(depModKey, depListEl)
                                        }
                                    }
                                })
                            }
                        }
                        else -> element(key, value)
                    }
                }
                if ("mixins" !in base && mixinConfigs.isNotEmpty()) {
                    element("mixins", buildTomlArray {
                        for (cfg in mixinConfigs) {
                            element(buildTomlTable { element("config", TomlLiteral(cfg)) })
                        }
                    })
                }
                if ("accessTransformers" !in base && atFiles.isNotEmpty()) {
                    element("accessTransformers", buildTomlArray {
                        for (file in atFiles) {
                            element(buildTomlTable { element("file", TomlLiteral(file)) })
                        }
                    })
                }
            }

            val target = File(outputDir, "META-INF/neoforge.mods.toml")
            target.parentFile.mkdirs()
            target.writeText(toml.encodeToString(TomlTable.serializer(), merged) + "\n")
        }

        fun mergeJarJarMetadata(neoforgeJars: List<File>, outputDir: File) {
            val seen = linkedMapOf<String, JsonElement>()
            for (jar in neoforgeJars) {
                ZipFile(jar).use { zip ->
                    val entry = zip.getEntry("META-INF/jarjar/metadata.json") ?: return@use
                    val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                    val root = Json.parseToJsonElement(text).jsonObject
                    val jars = root["jars"]?.jsonArray ?: return@use
                    for (item in jars) {
                        val obj = item.jsonObject
                        val id = obj["identifier"]?.jsonObject
                        val key = if (id != null) {
                            "${id["group"]?.jsonPrimitive?.content}:${id["artifact"]?.jsonPrimitive?.content}"
                        } else {
                            obj["path"]?.jsonPrimitive?.content ?: obj.toString()
                        }
                        val rewritten = obj.toMutableMap().apply {
                            val path = get("path")?.jsonPrimitive?.content
                            if (path != null && path.startsWith("META-INF/jarjar/")) {
                                put("path", JsonPrimitive(path.replace("META-INF/jarjar/", "META-INF/jars/")))
                            }
                        }
                        seen.putIfAbsent(key, JsonObject(rewritten))
                    }
                }
            }
            if (seen.isEmpty()) return
            val target = File(outputDir, "META-INF/jarjar/metadata.json")
            target.parentFile.mkdirs()
            val outObj = JsonObject(mapOf("jars" to JsonArray(seen.values.toList())))
            target.writeText(prettyJson.encodeToString(JsonObject.serializer(), outObj) + "\n")
        }
    }
}
