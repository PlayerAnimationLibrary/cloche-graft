package org.redlance.graft

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.redlance.graft.tasks.GraftMergeMetadataTask
import java.io.File
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MetadataMergerTest {

    private fun writeJar(file: File, entries: Map<String, String>): File {
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((name, text) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(text.toByteArray())
                zos.closeEntry()
            }
        }
        return file
    }

    @Test
    fun `merges and deduplicates SPI services across multiple versions and loaders`(@TempDir dir: Path) {
        val fabric262 = writeJar(
            dir.resolve("26.2-fabric.jar").toFile(),
            mapOf(
                "META-INF/services/com.example.Platform" to "com.example.FabricPlatform\n",
                "META-INF/services/com.example.Compat" to "com.example.Compat262\n",
            ),
        )
        val fabric263 = writeJar(
            dir.resolve("26.3-fabric.jar").toFile(),
            mapOf(
                "META-INF/services/com.example.Platform" to "com.example.FabricPlatform\n",
                "META-INF/services/com.example.Compat" to "com.example.Compat263\n",
            ),
        )
        val neo263 = writeJar(
            dir.resolve("26.3-neo.jar").toFile(),
            mapOf(
                "META-INF/services/com.example.Platform" to "com.example.NeoPlatform\n",
                "META-INF/services/com.example.Compat" to "com.example.Compat263\n",
            ),
        )

        val out = dir.resolve("out").toFile().apply { mkdirs() }
        GraftMergeMetadataTask.mergeServiceFiles(listOf(fabric262, fabric263, neo263), out)

        val platformLines = File(out, "META-INF/services/com.example.Platform").readLines()
        assertEquals(listOf("com.example.FabricPlatform", "com.example.NeoPlatform"), platformLines)

        val compatLines = File(out, "META-INF/services/com.example.Compat").readLines()
        assertEquals(listOf("com.example.Compat262", "com.example.Compat263"), compatLines)
    }

    @Test
    fun `merges fabric mod json, access wideners, neoforge toml, AT, and jarjar metadata`(@TempDir dir: Path) {
        val fabric262 = writeJar(
            dir.resolve("26.2-fabric.jar").toFile(),
            mapOf(
                "fabric.mod.json" to """
                    {
                      "schemaVersion": 1,
                      "id": "demo",
                      "version": "1.0.0",
                      "mixins": ["demo-common.mixins.json", "demo-26.2.mixins.json"],
                      "depends": { "minecraft": ">=26.2" },
                      "jars": [{"file": "META-INF/jars/lib-a.jar"}]
                    }
                """.trimIndent(),
                "demo.accessWidener" to "classTweaker\tv1\tofficial\naccessible\tclass\tnet/minecraft/A\n",
            ),
        )
        val fabric263 = writeJar(
            dir.resolve("26.3-fabric.jar").toFile(),
            mapOf(
                "fabric.mod.json" to """
                    {
                      "schemaVersion": 1,
                      "id": "demo",
                      "version": "1.0.0",
                      "mixins": ["demo-common.mixins.json", "demo-26.3.mixins.json"],
                      "depends": { "minecraft": ">=26.3" },
                      "jars": [{"file": "META-INF/jars/lib-a.jar"}, {"file": "META-INF/jars/lib-b.jar"}]
                    }
                """.trimIndent(),
                "demo.accessWidener" to "classTweaker\tv1\tofficial\naccessible\tclass\tnet/minecraft/A\naccessible\tclass\tnet/minecraft/B\n",
            ),
        )
        val neo262 = writeJar(
            dir.resolve("26.2-neo.jar").toFile(),
            mapOf(
                "META-INF/neoforge.mods.toml" to """
                    modLoader = "javafml"
                    loaderVersion = "*"
                    license = "MIT"
                    [[mods]]
                    modId = "demo"
                    version = "1.0.0"
                    [[mixins]]
                    config = "demo-common.mixins.json"
                    [[mixins]]
                    config = "demo-26.2.mixins.json"
                    [[dependencies.demo]]
                    modId = "minecraft"
                    type = "required"
                    versionRange = "[26.2,)"
                """.trimIndent(),
                "META-INF/accesstransformer.cfg" to "public net.minecraft.A\n",
                "META-INF/jarjar/metadata.json" to """
                    {"jars":[{"identifier":{"group":"org.example","artifact":"lib-a"},"path":"META-INF/jarjar/lib-a.jar"}]}
                """.trimIndent(),
            ),
        )
        val neo263 = writeJar(
            dir.resolve("26.3-neo.jar").toFile(),
            mapOf(
                "META-INF/neoforge.mods.toml" to """
                    modLoader = "javafml"
                    loaderVersion = "*"
                    license = "MIT"
                    [[mods]]
                    modId = "demo"
                    version = "1.0.0"
                    [[mixins]]
                    config = "demo-common.mixins.json"
                    [[mixins]]
                    config = "demo-26.3.mixins.json"
                    [[dependencies.demo]]
                    modId = "minecraft"
                    type = "required"
                    versionRange = "[26.3,)"
                """.trimIndent(),
                "META-INF/accesstransformer.cfg" to "public net.minecraft.A\npublic net.minecraft.B\n",
                "META-INF/jarjar/metadata.json" to """
                    {"jars":[{"identifier":{"group":"org.example","artifact":"lib-a"},"path":"META-INF/jarjar/lib-a.jar"},{"identifier":{"group":"org.example","artifact":"lib-b"},"path":"META-INF/jarjar/lib-b.jar"}]}
                """.trimIndent(),
            ),
        )

        val out = dir.resolve("out").toFile().apply { mkdirs() }
        val awName = GraftMergeMetadataTask.mergeAccessWideners(listOf(fabric262, fabric263), "demo", out)
        val hasAt = GraftMergeMetadataTask.mergeAccessTransformers(listOf(neo262, neo263), out)
        GraftMergeMetadataTask.mergeFabricModJsons(
            listOf(fabric262, fabric263),
            awName,
            mapOf("minecraft" to ">=26.2 <=26.3"),
            out,
        )
        GraftMergeMetadataTask.mergeNeoforgeModsTomls(
            listOf(neo262, neo263),
            hasAt,
            "demo",
            mapOf("minecraft" to "[26.2,26.4)"),
            out,
        )
        GraftMergeMetadataTask.mergeJarJarMetadata(listOf(neo262, neo263), out)

        // Verify Fabric JSON
        val fabricJson = Json.parseToJsonElement(File(out, "fabric.mod.json").readText()).jsonObject
        assertEquals(">=26.2 <=26.3", fabricJson["depends"]!!.jsonObject["minecraft"]!!.jsonPrimitive.content)
        assertEquals("demo.accessWidener", fabricJson["accessWidener"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("demo-common.mixins.json", "demo-26.2.mixins.json", "demo-26.3.mixins.json"),
            fabricJson["mixins"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(2, fabricJson["jars"]!!.jsonArray.size)

        // Verify AW + AT
        val awLines = File(out, "demo.accessWidener").readLines()
        assertEquals(3, awLines.size)
        val atLines = File(out, "META-INF/accesstransformer.cfg").readLines()
        assertEquals(listOf("public net.minecraft.A", "public net.minecraft.B"), atLines)

        // Verify NeoForge TOML
        val tomlText = File(out, "META-INF/neoforge.mods.toml").readText()
        assertTrue(tomlText.contains("[26.2,26.4)"))
        assertTrue(tomlText.contains("demo-26.2.mixins.json"))
        assertTrue(tomlText.contains("demo-26.3.mixins.json"))
        assertTrue(tomlText.contains("META-INF/accesstransformer.cfg"))

        // Verify jarjar metadata rewritten to META-INF/jars/
        val jarjarJson = Json.parseToJsonElement(File(out, "META-INF/jarjar/metadata.json").readText()).jsonObject
        val paths = jarjarJson["jars"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }
        assertEquals(listOf("META-INF/jars/lib-a.jar", "META-INF/jars/lib-b.jar"), paths)
    }
}
