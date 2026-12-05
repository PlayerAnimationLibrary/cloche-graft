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
import net.peanuuutz.tomlkt.TomlLiteral
import net.peanuuutz.tomlkt.TomlTable
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.redlance.graft.tasks.GraftMixinPluginGenerator.ClassProbe
import java.io.File
import java.util.zip.ZipFile

internal object GraftMixinMerger {
    private val prettyJson = Json { prettyPrint = true }
    private val toml = Toml { ignoreUnknownKeys = true }

    internal data class TargetInput(
        val name: String,
        val loader: String,
        val mcVersion: String,
        val jarFile: File,
        val classpathJars: List<File>,
    )

    internal data class MixinMergeResult(
        val fabricMixinConfigs: List<String>,
        val neoforgeMixinConfigs: List<String>,
        val generatedPluginClass: String?,
        val rules: Map<String, List<ClassProbe>>,
    )

    private data class ParsedConfig(
        val configPath: String,
        val json: JsonObject,
        val pkg: String,
        val plugin: String?,
        val refmap: String?,
        val mixins: List<String>,
        val client: List<String>,
        val server: List<String>,
    ) {
        val canMerge: Boolean
            get() = plugin.isNullOrBlank() && refmap.isNullOrBlank() && pkg.isNotBlank()
    }

    private data class MixinEntryInfo(
        val fqcn: String,
        val allowedTargets: LinkedHashSet<String> = linkedSetOf(),
        var mixinTargets: List<String> = emptyList(),
        var seenInCommonOrServer: Boolean = false,
    ) {
        val isClientOnly: Boolean
            get() = !seenInCommonOrServer
    }

    private data class MergedGroup(
        val commonPkg: String,
        val configs: List<ParsedConfig>,
    )

    private data class NamedMergedGroup(
        val configName: String,
        val commonPkg: String,
        val configs: List<ParsedConfig>,
        val inFabric: Boolean,
        val inNeoforge: Boolean,
        val audience: Set<String>,
    )

    fun process(
        targets: List<TargetInput>,
        modId: String,
        autoMixinPlugin: Boolean,
        mergeMixinConfigs: Boolean,
        outputDir: File,
        reportFile: File? = null,
        bundleJars: List<File> = emptyList(),
    ): MixinMergeResult {
        if (targets.isEmpty()) {
            return MixinMergeResult(emptyList(), emptyList(), null, emptyMap())
        }

        val parsedConfigs = linkedMapOf<String, ParsedConfig>()
        val targetsByConfig = linkedMapOf<String, LinkedHashSet<String>>()
        val mixinEntries = linkedMapOf<String, MixinEntryInfo>()

        for (target in targets) {
            if (!target.jarFile.isFile) continue
            val refs = linkedSetOf<String>()
            ZipFile(target.jarFile).use { zip ->
                readReferencedConfigs(zip, target.loader, refs)
                for (cfgPath in refs) {
                    targetsByConfig.computeIfAbsent(cfgPath) { linkedSetOf() }.add(target.name)
                    val parsed = parsedConfigs[cfgPath] ?: run {
                        val entry = zip.getEntry(cfgPath) ?: return@run null
                        val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                        val obj = Json.parseToJsonElement(text).jsonObject
                        parseConfig(cfgPath, obj).also { parsedConfigs[cfgPath] = it }
                    } ?: continue

                    val commonOrServerSet = (parsed.mixins + parsed.server).toSet()
                    for (rel in parsed.mixins + parsed.client + parsed.server) {
                        val fqcn = if (parsed.pkg.isNotEmpty()) "${parsed.pkg}.$rel" else rel
                        val info = mixinEntries.computeIfAbsent(fqcn) { MixinEntryInfo(fqcn) }
                        info.allowedTargets.add(target.name)
                        if (rel in commonOrServerSet) {
                            info.seenInCommonOrServer = true
                        }
                        if (info.mixinTargets.isEmpty()) {
                            val classPath = fqcn.replace('.', '/') + ".class"
                            zip.getEntry(classPath)?.let { ce ->
                                val bytes = zip.getInputStream(ce).use { it.readBytes() }
                                info.mixinTargets = extractMixinTargetClasses(bytes)
                            }
                        }
                    }
                }
            }
        }

        if (parsedConfigs.isEmpty()) {
            return MixinMergeResult(emptyList(), emptyList(), null, emptyMap())
        }

        val nonMixinClasses = collectNonMixinClasses(targets, bundleJars, mixinEntries.keys)
        val mergeableConfigs = if (mergeMixinConfigs) {
            parsedConfigs.values.filter { it.canMerge }
        } else {
            emptyList()
        }
        val rawMergedGroups = if (mergeableConfigs.size >= 2) {
            partitionMergeGroups(mergeableConfigs, nonMixinClasses)
        } else {
            emptyList()
        }
        val mergedPathsSet = rawMergedGroups.flatMap { g -> g.configs.map { it.configPath } }.toSet()
        val keptConfigs = parsedConfigs.values.filter { it.configPath !in mergedPathsSet }

        val targetsByName = targets.associateBy { it.name }
        val allTargetNames = targets.map { it.name }.toSet()
        val fabricTargetNames = targets.filter { it.loader == "fabric" }.map { it.name }.toSet()
        val neoforgeTargetNames = targets.filter { it.loader == "neoforge" }.map { it.name }.toSet()

        val usedNames = keptConfigs.mapTo(hashSetOf()) { it.configPath }
        val mergedGroups = rawMergedGroups.mapIndexed { index, group ->
            val configName = allocateMergedConfigName(modId, index, usedNames)
            val inFabric = group.configs.any { cfg ->
                targetsByConfig[cfg.configPath].orEmpty().any { it in fabricTargetNames }
            }
            val inNeoforge = group.configs.any { cfg ->
                targetsByConfig[cfg.configPath].orEmpty().any { it in neoforgeTargetNames }
            }
            val audience = buildSet {
                if (inFabric) addAll(fabricTargetNames)
                if (inNeoforge) addAll(neoforgeTargetNames)
            }
            NamedMergedGroup(configName, group.commonPkg, group.configs, inFabric, inNeoforge, audience)
        }

        val mixinAudience = linkedMapOf<String, Set<String>>()
        val autoGuardedConfigs = linkedSetOf<String>()

        for (group in mergedGroups) {
            for (cfg in group.configs) {
                for (rel in cfg.mixins + cfg.client + cfg.server) {
                    mixinAudience["${cfg.pkg}.$rel"] = group.audience
                }
            }
        }
        for (cfg in keptConfigs) {
            if (!cfg.plugin.isNullOrBlank()) continue
            val presentTargets = targetsByConfig[cfg.configPath].orEmpty()
            val audience = buildSet {
                if (presentTargets.any { it in fabricTargetNames }) addAll(fabricTargetNames)
                if (presentTargets.any { it in neoforgeTargetNames }) addAll(neoforgeTargetNames)
            }
            if (audience.size > presentTargets.size) {
                autoGuardedConfigs.add(cfg.configPath)
                for (rel in cfg.mixins + cfg.client + cfg.server) {
                    val fqcn = if (cfg.pkg.isNotEmpty()) "${cfg.pkg}.$rel" else rel
                    mixinAudience[fqcn] = audience
                }
            }
        }

        val rules = linkedMapOf<String, List<ClassProbe>>()
        if (autoMixinPlugin) {
            val conditionalMixins = mixinEntries.values.filter { info ->
                val audience = mixinAudience[info.fqcn] ?: return@filter false
                info.allowedTargets.size < audience.size && (audience - info.allowedTargets).isNotEmpty()
            }

            if (conditionalMixins.isNotEmpty()) {
                val classIndex = ClassNameIndex(targets)
                val allSiblingTargets = conditionalMixins.flatMap { it.mixinTargets }.distinct()

                for (info in conditionalMixins) {
                    val audience = mixinAudience[info.fqcn] ?: allTargetNames
                    val allowed = info.allowedTargets.mapNotNull(targetsByName::get)
                    val forbidden = (audience - info.allowedTargets).mapNotNull(targetsByName::get)
                    val probes = computeClassProbes(
                        mixinFqcn = info.fqcn,
                        allowed = allowed,
                        forbidden = forbidden,
                        preferredClasses = info.mixinTargets,
                        siblingClasses = allSiblingTargets,
                        allowClientOnlyClasses = info.isClientOnly,
                        classIndex = classIndex,
                    )
                    if (probes.isNotEmpty()) {
                        rules[info.fqcn] = probes
                    }
                }
            }
        }

        val pluginFqcn = if (rules.isNotEmpty() && autoMixinPlugin) {
            val sanitized = sanitizePackageSegment(modId)
            val fqcn = "org.redlance.graft.generated.$sanitized.GraftMixinPlugin"
            val bytes = GraftMixinPluginGenerator.generate(fqcn, rules)
            val classFile = File(outputDir, fqcn.replace('.', '/') + ".class")
            classFile.parentFile.mkdirs()
            classFile.writeBytes(bytes)
            fqcn
        } else {
            null
        }

        for (group in mergedGroups) {
            val needsPlugin = pluginFqcn != null && group.configs.any { cfg ->
                (cfg.mixins + cfg.client + cfg.server).any { rel -> "${cfg.pkg}.$rel" in rules }
            }
            val mergedJson = buildMergedConfigJson(
                configs = group.configs,
                commonPkg = group.commonPkg,
                pluginFqcn = if (needsPlugin) pluginFqcn else null,
            )
            val outFile = File(outputDir, group.configName)
            outFile.parentFile?.mkdirs()
            outFile.writeText(prettyJson.encodeToString(JsonObject.serializer(), mergedJson) + "\n")
        }

        for (cfg in keptConfigs) {
            val needsPlugin = pluginFqcn != null && cfg.configPath in autoGuardedConfigs
            val outJson = if (needsPlugin) {
                JsonObject(cfg.json.toMutableMap().apply {
                    put("plugin", JsonPrimitive(pluginFqcn!!))
                })
            } else {
                cfg.json
            }
            val outFile = File(outputDir, cfg.configPath)
            outFile.parentFile?.mkdirs()
            outFile.writeText(prettyJson.encodeToString(JsonObject.serializer(), outJson) + "\n")
        }

        val fabricConfigs = buildList {
            for (group in mergedGroups) {
                if (group.inFabric) add(group.configName)
            }
            for (cfg in keptConfigs) {
                if (targetsByConfig[cfg.configPath].orEmpty().any { it in fabricTargetNames }) {
                    add(cfg.configPath)
                }
            }
        }
        val neoforgeConfigs = buildList {
            for (group in mergedGroups) {
                if (group.inNeoforge) add(group.configName)
            }
            for (cfg in keptConfigs) {
                if (targetsByConfig[cfg.configPath].orEmpty().any { it in neoforgeTargetNames }) {
                    add(cfg.configPath)
                }
            }
        }

        reportFile?.let { rf ->
            rf.parentFile?.mkdirs()
            rf.writeText(buildString {
                val mergedSummary = if (mergedGroups.isEmpty()) {
                    "(disabled / not needed)"
                } else {
                    mergedGroups.joinToString { "${it.configName} (${it.commonPkg})" }
                }
                appendLine("Merged mixin config(s): $mergedSummary")
                appendLine("Generated plugin: ${pluginFqcn ?: "(none)"}")
                appendLine("Fabric configs: ${fabricConfigs.joinToString()}")
                appendLine("NeoForge configs: ${neoforgeConfigs.joinToString()}")
                appendLine("Generated rules (${rules.size}):")
                for ((mixin, probes) in rules) {
                    appendLine("  $mixin => ${probes.joinToString(" && ") { it.describe() }}")
                }
            })
        }

        return MixinMergeResult(
            fabricMixinConfigs = fabricConfigs,
            neoforgeMixinConfigs = neoforgeConfigs,
            generatedPluginClass = pluginFqcn,
            rules = rules,
        )
    }

    private fun allocateMergedConfigName(modId: String, index: Int, usedNames: MutableSet<String>): String {
        val preferred = if (index == 0) "$modId.mixins.json" else "$modId-merged-${index + 1}.mixins.json"
        if (usedNames.add(preferred)) return preferred
        val fallback = if (index == 0) "$modId-merged.mixins.json" else "$modId-merged-${index + 1}.mixins.json"
        if (usedNames.add(fallback)) return fallback
        var n = 2
        while (true) {
            val candidate = "$modId-merged-$n.mixins.json"
            if (usedNames.add(candidate)) return candidate
            n++
        }
    }

    private fun collectNonMixinClasses(
        targets: List<TargetInput>,
        bundleJars: List<File>,
        mixinFqcns: Set<String>,
    ): Set<String> {
        val nonMixins = hashSetOf<String>()
        val jars = (targets.map { it.jarFile } + bundleJars).distinct().filter { it.isFile }
        for (jar in jars) {
            runCatching {
                ZipFile(jar).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val e = entries.nextElement()
                        if (e.isDirectory || !e.name.endsWith(".class")) continue
                        if (e.name == "module-info.class" || e.name.startsWith("META-INF/")) continue
                        val fqcn = e.name.removeSuffix(".class").replace('/', '.')
                        val outer = fqcn.substringBefore('$')
                        if (fqcn !in mixinFqcns && outer !in mixinFqcns) {
                            nonMixins.add(fqcn)
                        }
                    }
                }
            }
        }
        return nonMixins
    }

    /**
     * SpongeMixin forbids loading any non-mixin class whose package starts with a mixin config's
     * `"package"`. Merging configs under [candidatePkg] is only safe if no non-mixin class falls
     * under [candidatePkg] unless it already belonged to one of the original config packages.
     */
    private fun isSafeMergedPackage(
        candidatePkg: String,
        configs: List<ParsedConfig>,
        nonMixinClasses: Set<String>,
    ): Boolean {
        if (candidatePkg.isEmpty()) return false
        val candidatePrefix = "$candidatePkg."
        val existingPrefixes = configs.map { "${it.pkg}." }
        return nonMixinClasses.none { cls ->
            cls.startsWith(candidatePrefix) && existingPrefixes.none { cls.startsWith(it) }
        }
    }

    private fun partitionMergeGroups(
        mergeableConfigs: List<ParsedConfig>,
        nonMixinClasses: Set<String>,
    ): List<MergedGroup> {
        val groups = mergeableConfigs.map { MergedGroup(it.pkg, listOf(it)) }.toMutableList()
        while (groups.size >= 2) {
            var bestI = -1
            var bestJ = -1
            var bestPkg = ""
            var bestDepth = -1

            for (i in groups.indices) {
                for (j in i + 1 until groups.size) {
                    val prefix = commonPackagePrefix(listOf(groups[i].commonPkg, groups[j].commonPkg))
                    if (prefix.isEmpty()) continue
                    val depth = prefix.count { it == '.' } + 1
                    if (depth <= bestDepth) continue
                    val combined = groups[i].configs + groups[j].configs
                    if (isSafeMergedPackage(prefix, combined, nonMixinClasses)) {
                        bestI = i
                        bestJ = j
                        bestPkg = prefix
                        bestDepth = depth
                    }
                }
            }

            if (bestI < 0) break
            groups[bestI] = MergedGroup(bestPkg, groups[bestI].configs + groups[bestJ].configs)
            groups.removeAt(bestJ)
        }
        return groups.filter { it.configs.size >= 2 }
    }

    private fun computeClassProbes(
        mixinFqcn: String,
        allowed: List<TargetInput>,
        forbidden: List<TargetInput>,
        preferredClasses: List<String>,
        siblingClasses: List<String>,
        allowClientOnlyClasses: Boolean,
        classIndex: ClassNameIndex,
    ): List<ClassProbe> {
        val chosen = linkedSetOf<ClassProbe>()
        val remaining = forbidden.toMutableList()

        // 1. Loader-only gate via loader marker class (no loader API calls)
        val allowedLoaders = allowed.map { it.loader }.toSet()
        if (allowedLoaders.size == 1 && remaining.any { it.loader !in allowedLoaders }) {
            val loaderProbe = when (allowedLoaders.single()) {
                "fabric" -> ClassProbe("net/fabricmc/loader/api/FabricLoader")
                "neoforge" -> ClassProbe("net/neoforged/fml/loading/FMLLoader")
                else -> null
            }
            if (loaderProbe != null) {
                chosen.add(loaderProbe)
                remaining.removeAll { it.loader !in allowedLoaders }
            }
        }
        if (remaining.isEmpty()) return chosen.toList()

        // 2. Prefer @Mixin target class(es) of this mixin or negations of sibling @Mixin target classes
        val preferredProbes = buildList {
            for (cls in preferredClasses) {
                if (allowClientOnlyClasses || !isClientOnlyClass(cls)) add(ClassProbe(cls))
            }
            for (cls in siblingClasses) {
                if (allowClientOnlyClasses || !isClientOnlyClass(cls)) add(ClassProbe(cls, negated = true))
            }
        }.filter { probe -> allowed.all { classIndex.matches(it.name, probe) } }

        greedyCover(preferredProbes, remaining, classIndex, chosen)
        if (remaining.isEmpty()) return chosen.toList()

        // 3. Pick distinguishing net/minecraft/* marker classes from target classpath JAR entry lists
        while (remaining.isNotEmpty()) {
            val marker = classIndex.findDistinguishingProbe(allowed, remaining, allowClientOnlyClasses) ?: break
            chosen.add(marker)
            if (!remaining.removeAll { !classIndex.matches(it.name, marker) }) break
        }

        if (remaining.isNotEmpty()) {
            error(
                "Graft autoMixinPlugin could not distinguish conditional mixin '$mixinFqcn' " +
                    "(allowed: ${allowed.map { it.name }}, unseparated forbidden: ${remaining.map { it.name }}). " +
                    "Specify a custom \"plugin\" in its mixin config or set autoMixinPlugin = false."
            )
        }

        return chosen.toList()
    }

    private fun isClientOnlyClass(internalName: String): Boolean =
        internalName.startsWith("net/minecraft/client/") ||
            internalName.startsWith("com/mojang/blaze3d/") ||
            internalName.startsWith("com/mojang/realmsclient/")

    private fun greedyCover(
        candidates: List<ClassProbe>,
        remaining: MutableList<TargetInput>,
        classIndex: ClassNameIndex,
        chosen: MutableSet<ClassProbe>,
    ) {
        while (remaining.isNotEmpty()) {
            var best: ClassProbe? = null
            var bestEliminated = 0
            for (probe in candidates) {
                if (probe in chosen) continue
                val eliminated = remaining.count { !classIndex.matches(it.name, probe) }
                if (eliminated > bestEliminated) {
                    bestEliminated = eliminated
                    best = probe
                    if (eliminated == remaining.size) break
                }
            }
            if (best == null || bestEliminated == 0) break
            chosen.add(best)
            remaining.removeAll { !classIndex.matches(it.name, best) }
        }
    }

    private fun extractMixinTargetClasses(bytecode: ByteArray): List<String> {
        val node = ClassNode()
        ClassReader(bytecode).accept(node, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        val result = linkedSetOf<String>()
        val anns = node.visibleAnnotations.orEmpty() + node.invisibleAnnotations.orEmpty()
        val mixinAnn = anns.firstOrNull { it.desc == "Lorg/spongepowered/asm/mixin/Mixin;" } ?: return emptyList()
        val vals = mixinAnn.values ?: return emptyList()
        var i = 0
        while (i + 1 < vals.size) {
            val key = vals[i] as String
            val v = vals[i + 1]
            if (key == "value" && v is List<*>) {
                v.filterIsInstance<Type>().forEach { result.add(it.internalName) }
            } else if (key == "targets" && v is List<*>) {
                v.filterIsInstance<String>().filter(String::isNotBlank).forEach {
                    result.add(it.replace('.', '/').removePrefix("L").removeSuffix(";"))
                }
            }
            i += 2
        }
        return result.toList()
    }

    private fun readReferencedConfigs(zip: ZipFile, loader: String, out: MutableSet<String>) {
        if (loader == "fabric") {
            zip.getEntry("fabric.mod.json")?.let { entry ->
                val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                val obj = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                obj?.get("mixins")?.jsonArray?.forEach { el ->
                    val name = when (el) {
                        is JsonPrimitive -> el.content
                        is JsonObject -> el["config"]?.jsonPrimitive?.content
                        else -> null
                    }
                    if (!name.isNullOrBlank()) out.add(name)
                }
            }
        } else if (loader == "neoforge") {
            zip.getEntry("META-INF/neoforge.mods.toml")?.let { entry ->
                val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                val table = runCatching { toml.parseToTomlTable(text) }.getOrNull()
                (table?.get("mixins") as? TomlArray)?.forEach { el ->
                    val name = ((el as? TomlTable)?.get("config") as? TomlLiteral)?.content
                    if (!name.isNullOrBlank()) out.add(name)
                }
            }
        }
    }

    private fun parseConfig(path: String, obj: JsonObject): ParsedConfig {
        fun readList(key: String): List<String> =
            (obj[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()

        return ParsedConfig(
            configPath = path,
            json = obj,
            pkg = (obj["package"] as? JsonPrimitive)?.content.orEmpty(),
            plugin = (obj["plugin"] as? JsonPrimitive)?.content,
            refmap = (obj["refmap"] as? JsonPrimitive)?.content,
            mixins = readList("mixins"),
            client = readList("client"),
            server = readList("server"),
        )
    }

    internal fun commonPackagePrefix(packages: List<String>): String {
        if (packages.isEmpty()) return ""
        val split = packages.map { it.split('.').filter(String::isNotEmpty) }
        val minLen = split.minOf { it.size }
        val common = mutableListOf<String>()
        for (i in 0 until minLen) {
            val seg = split[0][i]
            if (split.all { it[i] == seg }) common.add(seg) else break
        }
        return common.joinToString(".")
    }

    private fun buildMergedConfigJson(
        configs: List<ParsedConfig>,
        commonPkg: String,
        pluginFqcn: String?,
    ): JsonObject {
        val mergedMixins = linkedSetOf<String>()
        val mergedClient = linkedSetOf<String>()
        val mergedServer = linkedSetOf<String>()

        fun relativize(pkg: String, entry: String): String = "$pkg.$entry".removePrefix("$commonPkg.")

        var required = false
        var bestCompatLevel: String? = null
        var bestCompatNum = -1
        var minVersion: String? = null
        var injectors: JsonElement? = null

        for (cfg in configs) {
            cfg.mixins.forEach { mergedMixins.add(relativize(cfg.pkg, it)) }
            cfg.client.forEach { mergedClient.add(relativize(cfg.pkg, it)) }
            cfg.server.forEach { mergedServer.add(relativize(cfg.pkg, it)) }

            if ((cfg.json["required"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() == true) {
                required = true
            }
            val compat = (cfg.json["compatibilityLevel"] as? JsonPrimitive)?.content
            if (compat != null) {
                val num = compat.removePrefix("JAVA_").toIntOrNull() ?: 0
                if (num > bestCompatNum) {
                    bestCompatNum = num
                    bestCompatLevel = compat
                }
            }
            if (minVersion == null) minVersion = (cfg.json["minVersion"] as? JsonPrimitive)?.content
            if (injectors == null && cfg.json["injectors"] != null) injectors = cfg.json["injectors"]
        }

        val map = linkedMapOf<String, JsonElement>()
        map["required"] = JsonPrimitive(required)
        if (minVersion != null) map["minVersion"] = JsonPrimitive(minVersion)
        map["package"] = JsonPrimitive(commonPkg)
        if (bestCompatLevel != null) map["compatibilityLevel"] = JsonPrimitive(bestCompatLevel)
        if (pluginFqcn != null) map["plugin"] = JsonPrimitive(pluginFqcn)
        if (mergedMixins.isNotEmpty()) map["mixins"] = JsonArray(mergedMixins.map(::JsonPrimitive))
        if (mergedClient.isNotEmpty()) map["client"] = JsonArray(mergedClient.map(::JsonPrimitive))
        if (mergedServer.isNotEmpty()) map["server"] = JsonArray(mergedServer.map(::JsonPrimitive))
        if (injectors != null) map["injectors"] = injectors

        return JsonObject(map)
    }

    internal fun sanitizePackageSegment(modId: String): String {
        val cleaned = modId.lowercase().replace(Regex("[^a-z0-9_]"), "_")
        return if (cleaned.isEmpty() || cleaned[0].isDigit()) "m_$cleaned" else cleaned
    }

    /**
     * Indexes `.class` entry names per target from zip central directories (never parses target class bytecode).
     */
    private class ClassNameIndex(targets: List<TargetInput>) {
        private val classesByTarget: Map<String, Set<String>> = targets.associate { target ->
            val set = hashSetOf<String>()
            val jars = (target.classpathJars + target.jarFile).distinct().filter { it.isFile && it.extension.equals("jar", true) }
            for (jar in jars) {
                runCatching {
                    ZipFile(jar).use { zip ->
                        val entries = zip.entries()
                        while (entries.hasMoreElements()) {
                            val e = entries.nextElement()
                            if (!e.isDirectory && e.name.endsWith(".class") && !e.name.startsWith("META-INF/")) {
                                set.add(e.name.removeSuffix(".class"))
                            }
                        }
                    }
                }
            }
            target.name to set
        }

        fun matches(targetName: String, probe: ClassProbe): Boolean {
            val present = probe.internalName in classesByTarget[targetName].orEmpty()
            return probe.negated != present
        }

        fun findDistinguishingProbe(
            allowed: List<TargetInput>,
            remaining: List<TargetInput>,
            allowClientOnlyClasses: Boolean,
        ): ClassProbe? {
            val allowedSets = allowed.map { classesByTarget[it.name].orEmpty() }
            val forbiddenSets = remaining.map { classesByTarget[it.name].orEmpty() }
            if (allowedSets.isEmpty() || forbiddenSets.isEmpty()) return null

            val commonAllowed = allowedSets.reduce { acc, s -> acc intersect s }
            val anyAllowed = allowedSets.reduce { acc, s -> acc union s }
            val anyForbidden = forbiddenSets.reduce { acc, s -> acc union s }

            fun pickBest(candidates: Sequence<String>, negated: Boolean): ClassProbe? =
                candidates
                    .map { cls -> cls to forbiddenSets.count { if (negated) cls in it else cls !in it } }
                    .filter { it.second > 0 }
                    .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
                    .firstOrNull()
                    ?.let { ClassProbe(it.first, negated) }

            val isServerSafeMc = { s: String -> s.startsWith("net/minecraft/") && !isClientOnlyClass(s) }
            val isServerSafeGame = { s: String -> (s.startsWith("net/minecraft/") || s.startsWith("com/mojang/")) && !isClientOnlyClass(s) }

            // 1. Prefer top-level common/server net/minecraft/* classes (safe on both client & dedicated server)
            pickBest(commonAllowed.asSequence().filter { isServerSafeMc(it) && '$' !in it }, false)?.let { return it }
            pickBest(anyForbidden.asSequence().filter { isServerSafeMc(it) && '$' !in it && it !in anyAllowed }, true)?.let { return it }

            // 2. Inner common/server net/minecraft/* and com/mojang/* classes
            pickBest(commonAllowed.asSequence().filter(isServerSafeGame), false)?.let { return it }
            pickBest(anyForbidden.asSequence().filter { isServerSafeGame(it) && it !in anyAllowed }, true)?.let { return it }

            if (allowClientOnlyClasses) {
                val isGame = { s: String -> s.startsWith("net/minecraft/") || s.startsWith("com/mojang/") }
                pickBest(commonAllowed.asSequence().filter { isGame(it) && '$' !in it }, false)?.let { return it }
                pickBest(anyForbidden.asSequence().filter { isGame(it) && '$' !in it && it !in anyAllowed }, true)?.let { return it }
                pickBest(commonAllowed.asSequence().filter(isGame), false)?.let { return it }
                pickBest(anyForbidden.asSequence().filter { isGame(it) && it !in anyAllowed }, true)?.let { return it }
            }

            return null
        }
    }
}
