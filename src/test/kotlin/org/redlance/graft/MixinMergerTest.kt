package org.redlance.graft

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.util.CheckClassAdapter
import org.objectweb.asm.util.TraceClassVisitor
import org.redlance.graft.tasks.GraftMixinMerger
import org.redlance.graft.tasks.GraftMixinMerger.TargetInput
import org.redlance.graft.tasks.GraftMixinPluginGenerator
import org.redlance.graft.tasks.GraftMixinPluginGenerator.ClassProbe
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.net.URI
import java.net.URL
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MixinMergerTest {

    @Test
    fun `merges compatible configs, keeps custom plugin config, and generates valid bytecode plugin`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()

        val mc261Jar = createClassJar(
            File(dir, "mc-26.1.jar"),
            listOf(
                "net/minecraft/world/entity/Player",
                "net/minecraft/world/level/Legacy261Feature",
                "net/minecraft/client/renderer/OldRenderer261",
            ),
        )
        val mc263Jar = createClassJar(
            File(dir, "mc-26.3.jar"),
            listOf(
                "net/minecraft/world/entity/Player",
                "net/minecraft/world/level/Modern263Feature",
                "net/minecraft/client/renderer/NewRenderer263",
            ),
        )
        val fabricApiJar = createClassJar(File(dir, "fabric-loader.jar"), listOf("net/fabricmc/loader/api/FabricLoader"))
        val neoforgeApiJar = createClassJar(File(dir, "neoforge-loader.jar"), listOf("net/neoforged/fml/loading/FMLLoader"))

        val commonCfg = """
            {
              "required": true,
              "minVersion": "0.8",
              "package": "com.example.mod.mixin",
              "compatibilityLevel": "JAVA_21",
              "mixins": ["PlayerCommonMixin"],
              "injectors": { "defaultRequire": 1 }
            }
        """.trimIndent()
        val v261Cfg = """
            {
              "required": true,
              "package": "com.example.mod.mixin.v261",
              "compatibilityLevel": "JAVA_21",
              "mixins": ["World261Mixin"],
              "client": ["Render261Mixin"]
            }
        """.trimIndent()
        val v263Cfg = """
            {
              "required": true,
              "package": "com.example.mod.mixin.v263",
              "compatibilityLevel": "JAVA_25",
              "mixins": ["World263Mixin"],
              "client": ["Render263Mixin"]
            }
        """.trimIndent()
        val fabricOnlyCfg = """
            {
              "required": true,
              "package": "com.example.mod.mixin.fabric",
              "compatibilityLevel": "JAVA_21",
              "mixins": ["FabricOnlyMixin"]
            }
        """.trimIndent()
        val customPluginCfg = """
            {
              "required": true,
              "package": "com.example.mod.custom",
              "plugin": "com.example.mod.custom.MyCustomPlugin",
              "mixins": ["CustomMixin"]
            }
        """.trimIndent()

        val render261Bytes = mixinClassBytes("com/example/mod/mixin/v261/Render261Mixin", "net/minecraft/client/renderer/OldRenderer261")
        val render263Bytes = mixinClassBytes("com/example/mod/mixin/v263/Render263Mixin", "net/minecraft/client/renderer/NewRenderer263")
        val world261Bytes = mixinClassBytes("com/example/mod/mixin/v261/World261Mixin", "net/minecraft/world/entity/Player")
        val world263Bytes = mixinClassBytes("com/example/mod/mixin/v263/World263Mixin", "net/minecraft/world/entity/Player")

        val jar261Fabric = createJar(
            File(dir, "26.1-fabric.jar"),
            mapOf(
                "fabric.mod.json" to """{"schemaVersion":1,"id":"demo-mod","version":"1.0","mixins":["demo.mixins.json","demo-26_1.mixins.json","demo-fabric.mixins.json","demo-custom.mixins.json"]}""".toByteArray(),
                "demo.mixins.json" to commonCfg.toByteArray(),
                "demo-26_1.mixins.json" to v261Cfg.toByteArray(),
                "demo-fabric.mixins.json" to fabricOnlyCfg.toByteArray(),
                "demo-custom.mixins.json" to customPluginCfg.toByteArray(),
                "com/example/mod/mixin/v261/Render261Mixin.class" to render261Bytes,
                "com/example/mod/mixin/v261/World261Mixin.class" to world261Bytes,
            ),
        )
        val jar263Fabric = createJar(
            File(dir, "26.3-fabric.jar"),
            mapOf(
                "fabric.mod.json" to """{"schemaVersion":1,"id":"demo-mod","version":"1.0","mixins":["demo.mixins.json","demo-26_3.mixins.json","demo-fabric.mixins.json","demo-custom.mixins.json"]}""".toByteArray(),
                "demo.mixins.json" to commonCfg.toByteArray(),
                "demo-26_3.mixins.json" to v263Cfg.toByteArray(),
                "demo-fabric.mixins.json" to fabricOnlyCfg.toByteArray(),
                "demo-custom.mixins.json" to customPluginCfg.toByteArray(),
                "com/example/mod/mixin/v263/Render263Mixin.class" to render263Bytes,
                "com/example/mod/mixin/v263/World263Mixin.class" to world263Bytes,
            ),
        )
        val jar261Neoforge = createJar(
            File(dir, "26.1-neoforge.jar"),
            mapOf(
                "META-INF/neoforge.mods.toml" to """
                    modLoader="javafml"
                    [[mixins]]
                    config="demo.mixins.json"
                    [[mixins]]
                    config="demo-26_1.mixins.json"
                    [[mixins]]
                    config="demo-custom.mixins.json"
                """.trimIndent().toByteArray(),
                "demo.mixins.json" to commonCfg.toByteArray(),
                "demo-26_1.mixins.json" to v261Cfg.toByteArray(),
                "demo-custom.mixins.json" to customPluginCfg.toByteArray(),
                "com/example/mod/mixin/v261/Render261Mixin.class" to render261Bytes,
                "com/example/mod/mixin/v261/World261Mixin.class" to world261Bytes,
            ),
        )
        val jar263Neoforge = createJar(
            File(dir, "26.3-neoforge.jar"),
            mapOf(
                "META-INF/neoforge.mods.toml" to """
                    modLoader="javafml"
                    [[mixins]]
                    config="demo.mixins.json"
                    [[mixins]]
                    config="demo-26_3.mixins.json"
                    [[mixins]]
                    config="demo-custom.mixins.json"
                """.trimIndent().toByteArray(),
                "demo.mixins.json" to commonCfg.toByteArray(),
                "demo-26_3.mixins.json" to v263Cfg.toByteArray(),
                "demo-custom.mixins.json" to customPluginCfg.toByteArray(),
                "com/example/mod/mixin/v263/Render263Mixin.class" to render263Bytes,
                "com/example/mod/mixin/v263/World263Mixin.class" to world263Bytes,
            ),
        )

        val outDir = File(dir, "out")
        val reportFile = File(dir, "report.txt")
        val result = GraftMixinMerger.process(
            targets = listOf(
                TargetInput("26.1:fabric", "fabric", "26.1", jar261Fabric, listOf(mc261Jar, fabricApiJar)),
                TargetInput("26.3:fabric", "fabric", "26.3", jar263Fabric, listOf(mc263Jar, fabricApiJar)),
                TargetInput("26.1:neoforge", "neoforge", "26.1", jar261Neoforge, listOf(mc261Jar, neoforgeApiJar)),
                TargetInput("26.3:neoforge", "neoforge", "26.3", jar263Neoforge, listOf(mc263Jar, neoforgeApiJar)),
            ),
            modId = "demo-mod",
            autoMixinPlugin = true,
            mergeMixinConfigs = true,
            outputDir = outDir,
            reportFile = reportFile,
        )

        assertEquals(listOf("demo-mod.mixins.json", "demo-custom.mixins.json"), result.fabricMixinConfigs)
        assertEquals(listOf("demo-mod.mixins.json", "demo-custom.mixins.json"), result.neoforgeMixinConfigs)
        assertEquals("org.redlance.graft.generated.demo_mod.GraftMixinPlugin", result.generatedPluginClass)

        val mergedJson = Json.parseToJsonElement(File(outDir, "demo-mod.mixins.json").readText()).jsonObject
        assertEquals("com.example.mod.mixin", mergedJson["package"]?.jsonPrimitive?.content)
        assertEquals("JAVA_25", mergedJson["compatibilityLevel"]?.jsonPrimitive?.content)
        assertEquals(result.generatedPluginClass, mergedJson["plugin"]?.jsonPrimitive?.content)
        assertEquals(
            listOf("PlayerCommonMixin", "v261.World261Mixin", "fabric.FabricOnlyMixin", "v263.World263Mixin"),
            mergedJson["mixins"]?.jsonArray?.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("v261.Render261Mixin", "v263.Render263Mixin"),
            mergedJson["client"]?.jsonArray?.map { it.jsonPrimitive.content },
        )

        val keptJson = Json.parseToJsonElement(File(outDir, "demo-custom.mixins.json").readText()).jsonObject
        assertEquals("com.example.mod.custom.MyCustomPlugin", keptJson["plugin"]?.jsonPrimitive?.content)

        // Common/server mixins must never probe client-only classes
        val world261Probes = result.rules["com.example.mod.mixin.v261.World261Mixin"]!!
        assertTrue(world261Probes.none { it.internalName.startsWith("net/minecraft/client/") }, world261Probes.toString())
        val world263Probes = result.rules["com.example.mod.mixin.v263.World263Mixin"]!!
        assertTrue(world263Probes.none { it.internalName.startsWith("net/minecraft/client/") }, world263Probes.toString())

        // Unconditional common mixin has no rule (falls through to return true)
        assertNull(result.rules["com.example.mod.mixin.PlayerCommonMixin"])

        // Verify generated bytecode via ASM CheckClassAdapter
        val pluginClassFile = File(outDir, "org/redlance/graft/generated/demo_mod/GraftMixinPlugin.class")
        assertTrue(pluginClassFile.isFile)
        val pluginBytes = pluginClassFile.readBytes()
        val verifyOut = StringWriter()
        CheckClassAdapter.verify(ClassReader(pluginBytes), false, PrintWriter(verifyOut))
        assertEquals("", verifyOut.toString(), "Bytecode verification output should be empty:\n$verifyOut")

        // Ensure zero ASM, bytecode-provider, or stream-opening calls exist in the generated plugin
        val disassembled = StringWriter()
        ClassReader(pluginBytes).accept(TraceClassVisitor(PrintWriter(disassembled)), 0)
        val trace = disassembled.toString()
        assertFalse(trace.contains("getBytecodeProvider"), trace)
        assertFalse(trace.contains("ClassReader"), trace)
        assertFalse(trace.contains("getResourceAsStream"), trace)
        assertFalse(trace.contains("InputStream"), trace)
        assertTrue(trace.contains("getResource (Ljava/lang/String;)Ljava/net/URL;"), trace)

        // 1. MC 26.1 Dedicated Server (Fabric) — no net/minecraft/client/* classes present
        val server261Plugin = instantiatePlugin(
            result.generatedPluginClass!!,
            pluginBytes,
            setOf(
                "net/fabricmc/loader/api/FabricLoader",
                "net/minecraft/world/entity/Player",
                "net/minecraft/world/level/Legacy261Feature",
            ),
        )
        assertNull(server261Plugin.refMapperConfig)
        assertNull(server261Plugin.mixins)
        assertTrue(server261Plugin.shouldApplyMixin("net.minecraft.world.entity.Player", "com.example.mod.mixin.PlayerCommonMixin"))
        assertTrue(server261Plugin.shouldApplyMixin("net.minecraft.world.entity.Player", "com.example.mod.mixin.v261.World261Mixin"))
        assertFalse(server261Plugin.shouldApplyMixin("net.minecraft.world.entity.Player", "com.example.mod.mixin.v263.World263Mixin"))
        assertTrue(server261Plugin.shouldApplyMixin("net.minecraft.world.entity.Player", "com.example.mod.mixin.fabric.FabricOnlyMixin"))

        // 2. MC 26.3 Client (NeoForge)
        val client263Plugin = instantiatePlugin(
            result.generatedPluginClass!!,
            pluginBytes,
            setOf(
                "net/neoforged/fml/loading/FMLLoader",
                "net/minecraft/world/entity/Player",
                "net/minecraft/world/level/Modern263Feature",
                "net/minecraft/client/renderer/NewRenderer263",
            ),
        )
        assertTrue(client263Plugin.shouldApplyMixin("net.minecraft.world.entity.Player", "com.example.mod.mixin.PlayerCommonMixin"))
        assertFalse(client263Plugin.shouldApplyMixin("net.minecraft.world.entity.Player", "com.example.mod.mixin.v261.World261Mixin"))
        assertTrue(client263Plugin.shouldApplyMixin("net.minecraft.world.entity.Player", "com.example.mod.mixin.v263.World263Mixin"))
        assertFalse(client263Plugin.shouldApplyMixin("net.minecraft.client.renderer.OldRenderer261", "com.example.mod.mixin.v261.Render261Mixin"))
        assertTrue(client263Plugin.shouldApplyMixin("net.minecraft.client.renderer.NewRenderer263", "com.example.mod.mixin.v263.Render263Mixin"))
        assertFalse(client263Plugin.shouldApplyMixin("net.minecraft.world.entity.Player", "com.example.mod.mixin.fabric.FabricOnlyMixin"))

        assertTrue(reportFile.isFile)
        val reportText = reportFile.readText()
        assertTrue(reportText.contains("Generated plugin: ${result.generatedPluginClass}"), reportText)
        assertTrue(reportText.contains("FabricOnlyMixin => hasClass(\"net/fabricmc/loader/api/FabricLoader.class\")"), reportText)
    }

    @Test
    fun `handles multi-probe negated and positive rules cleanly`() {
        val fqcn = "org.redlance.graft.generated.multi.GraftMixinPlugin"
        val bytes = GraftMixinPluginGenerator.generate(
            targetFqcn = fqcn,
            rules = linkedMapOf(
                "com.example.SinglePos" to listOf(
                    ClassProbe("net/minecraft/Foo"),
                ),
                "com.example.SingleNeg" to listOf(
                    ClassProbe("net/minecraft/Bar", negated = true),
                ),
                "com.example.Combo" to listOf(
                    ClassProbe("net/fabricmc/loader/api/FabricLoader"),
                    ClassProbe("net/minecraft/AddedIn262"),
                    ClassProbe("net/minecraft/AddedIn263", negated = true),
                ),
            ),
        )

        val verifyOut = StringWriter()
        CheckClassAdapter.verify(ClassReader(bytes), false, PrintWriter(verifyOut))
        assertEquals("", verifyOut.toString())

        val pluginMatch = instantiatePlugin(
            fqcn,
            bytes,
            setOf("net/minecraft/Foo", "net/fabricmc/loader/api/FabricLoader", "net/minecraft/AddedIn262"),
        )
        assertTrue(pluginMatch.shouldApplyMixin("t", "com.example.SinglePos"))
        assertTrue(pluginMatch.shouldApplyMixin("t", "com.example.SingleNeg"))
        assertTrue(pluginMatch.shouldApplyMixin("t", "com.example.Combo"))
        assertTrue(pluginMatch.shouldApplyMixin("t", "com.example.Unlisted"))

        val pluginMiss = instantiatePlugin(
            fqcn,
            bytes,
            setOf("net/minecraft/Bar", "net/fabricmc/loader/api/FabricLoader", "net/minecraft/AddedIn262", "net/minecraft/AddedIn263"),
        )
        assertFalse(pluginMiss.shouldApplyMixin("t", "com.example.SinglePos"))
        assertFalse(pluginMiss.shouldApplyMixin("t", "com.example.SingleNeg"))
        assertFalse(pluginMiss.shouldApplyMixin("t", "com.example.Combo"))
    }

    @Test
    fun `never merges configs into a parent package that contains non-mixin classes`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()

        val mc261Jar = createClassJar(File(dir, "mc-26.1.jar"), listOf("net/minecraft/Legacy261"))
        val mc263Jar = createClassJar(File(dir, "mc-26.3.jar"), listOf("net/minecraft/Modern263"))
        val bundleJar = createClassJar(File(dir, "bundle.jar"), listOf("com/example/mod/api/SomeApiClass"))

        val archCfg = """{"required":true,"package":"com.example.mod.arch.mixin","mixins":["CommonMixin"]}"""
        val v261Cfg = """{"required":true,"package":"com.example.mod.arch.mixin.v261","mixins":["Only261Mixin"]}"""
        val neoCfg = """{"required":true,"package":"com.example.mod.neoforge.mixins","mixins":["NeoOnlyMixin"]}"""

        val dummyClass = byteArrayOf(0xCA.toByte(), 0xFE.toByte())
        val jar261Fabric = createJar(
            File(dir, "26.1-fabric.jar"),
            mapOf(
                "fabric.mod.json" to """{"schemaVersion":1,"id":"emotecraft","version":"1.0","mixins":["mod-arch.mixins.json","mod-26_1.mixins.json"]}""".toByteArray(),
                "mod-arch.mixins.json" to archCfg.toByteArray(),
                "mod-26_1.mixins.json" to v261Cfg.toByteArray(),
                "com/example/mod/main/IPlayerEntity.class" to dummyClass,
            ),
        )
        val jar263Fabric = createJar(
            File(dir, "26.3-fabric.jar"),
            mapOf(
                "fabric.mod.json" to """{"schemaVersion":1,"id":"emotecraft","version":"1.0","mixins":["mod-arch.mixins.json"]}""".toByteArray(),
                "mod-arch.mixins.json" to archCfg.toByteArray(),
                "com/example/mod/main/IPlayerEntity.class" to dummyClass,
            ),
        )
        val jar261Neoforge = createJar(
            File(dir, "26.1-neoforge.jar"),
            mapOf(
                "META-INF/neoforge.mods.toml" to """
                    modLoader="javafml"
                    [[mixins]]
                    config="mod-arch.mixins.json"
                    [[mixins]]
                    config="mod-26_1.mixins.json"
                    [[mixins]]
                    config="mod-neo.mixins.json"
                """.trimIndent().toByteArray(),
                "mod-arch.mixins.json" to archCfg.toByteArray(),
                "mod-26_1.mixins.json" to v261Cfg.toByteArray(),
                "mod-neo.mixins.json" to neoCfg.toByteArray(),
                "com/example/mod/main/IPlayerEntity.class" to dummyClass,
            ),
        )
        val jar263Neoforge = createJar(
            File(dir, "26.3-neoforge.jar"),
            mapOf(
                "META-INF/neoforge.mods.toml" to """
                    modLoader="javafml"
                    [[mixins]]
                    config="mod-arch.mixins.json"
                    [[mixins]]
                    config="mod-neo.mixins.json"
                """.trimIndent().toByteArray(),
                "mod-arch.mixins.json" to archCfg.toByteArray(),
                "mod-neo.mixins.json" to neoCfg.toByteArray(),
                "com/example/mod/main/IPlayerEntity.class" to dummyClass,
            ),
        )

        val outDir = File(dir, "out")
        val result = GraftMixinMerger.process(
            targets = listOf(
                TargetInput("26.1:fabric", "fabric", "26.1", jar261Fabric, listOf(mc261Jar)),
                TargetInput("26.3:fabric", "fabric", "26.3", jar263Fabric, listOf(mc263Jar)),
                TargetInput("26.1:neoforge", "neoforge", "26.1", jar261Neoforge, listOf(mc261Jar)),
                TargetInput("26.3:neoforge", "neoforge", "26.3", jar263Neoforge, listOf(mc263Jar)),
            ),
            modId = "emotecraft",
            autoMixinPlugin = true,
            mergeMixinConfigs = true,
            outputDir = outDir,
            bundleJars = listOf(bundleJar),
        )

        // arch + v261 merge cleanly under com.example.mod.arch.mixin, while mod-neo stays separate and NeoForge-only
        assertEquals(listOf("emotecraft.mixins.json"), result.fabricMixinConfigs)
        assertEquals(listOf("emotecraft.mixins.json", "mod-neo.mixins.json"), result.neoforgeMixinConfigs)

        val mergedJson = Json.parseToJsonElement(File(outDir, "emotecraft.mixins.json").readText()).jsonObject
        assertEquals("com.example.mod.arch.mixin", mergedJson["package"]?.jsonPrimitive?.content)
        assertEquals(
            listOf("CommonMixin", "v261.Only261Mixin"),
            mergedJson["mixins"]?.jsonArray?.map { it.jsonPrimitive.content },
        )

        val neoJson = Json.parseToJsonElement(File(outDir, "mod-neo.mixins.json").readText()).jsonObject
        assertEquals("com.example.mod.neoforge.mixins", neoJson["package"]?.jsonPrimitive?.content)
        assertNull(neoJson["plugin"])
        assertNull(result.rules["com.example.mod.neoforge.mixins.NeoOnlyMixin"])
    }

    @Test
    fun `fails loudly when targets cannot be distinguished by any classpath class`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        val identicalMcJar = createClassJar(File(dir, "mc.jar"), listOf("net/minecraft/world/entity/Player"))
        val jar1 = createJar(
            File(dir, "t1.jar"),
            mapOf(
                "fabric.mod.json" to """{"schemaVersion":1,"id":"demo","version":"1.0","mixins":["a.mixins.json"]}""".toByteArray(),
                "a.mixins.json" to """{"required":true,"package":"com.demo","mixins":["OnlyT1Mixin"]}""".toByteArray(),
            ),
        )
        val jar2 = createJar(
            File(dir, "t2.jar"),
            mapOf(
                "fabric.mod.json" to """{"schemaVersion":1,"id":"demo","version":"1.0","mixins":["b.mixins.json"]}""".toByteArray(),
                "b.mixins.json" to """{"required":true,"package":"com.demo","mixins":["OnlyT2Mixin"]}""".toByteArray(),
            ),
        )

        val ex = assertThrows<IllegalStateException> {
            GraftMixinMerger.process(
                targets = listOf(
                    TargetInput("26.1:fabric", "fabric", "26.1", jar1, listOf(identicalMcJar)),
                    TargetInput("26.2:fabric", "fabric", "26.2", jar2, listOf(identicalMcJar)),
                ),
                modId = "demo",
                autoMixinPlugin = true,
                mergeMixinConfigs = true,
                outputDir = File(dir, "out"),
            )
        }
        assertNotNull(ex.message)
        assertTrue(ex.message!!.contains("OnlyT1Mixin"), ex.message)
    }

    private fun instantiatePlugin(fqcn: String, bytes: ByteArray, presentClasses: Set<String>): IMixinConfigPlugin {
        val resources = presentClasses.mapTo(hashSetOf()) { "$it.class" }
        val dummyUrl = URI("file:///virtual.class").toURL()
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun getResource(name: String): URL? =
                if (name in resources) dummyUrl else null

            fun define(name: String, data: ByteArray): Class<*> = defineClass(name, data, 0, data.size)
        }
        return loader.define(fqcn, bytes).getDeclaredConstructor().newInstance() as IMixinConfigPlugin
    }

    private fun mixinClassBytes(internalName: String, targetInternalName: String): ByteArray {
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
        val av = cw.visitAnnotation("Lorg/spongepowered/asm/mixin/Mixin;", false)
        val arr = av.visitArray("value")
        arr.visit(null, Type.getObjectType(targetInternalName))
        arr.visitEnd()
        av.visitEnd()
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun createClassJar(file: File, internalNames: List<String>): File {
        val entries = internalNames.associate { "$it.class" to byteArrayOf(0xCA.toByte(), 0xFE.toByte()) }
        return createJar(file, entries)
    }

    private fun createJar(file: File, entries: Map<String, ByteArray>): File {
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return file
    }
}
