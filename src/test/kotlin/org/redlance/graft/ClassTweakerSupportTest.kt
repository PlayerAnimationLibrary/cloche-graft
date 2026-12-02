package org.redlance.graft

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ClassTweakerSupportTest {

    @Test
    fun `injects interfaces via Fabric ClassTweaker without mutating hard-linked cache`(@TempDir dir: Path) {
        val ctFile = dir.resolve("mod.ct").toFile().apply {
            writeText(
                """
                classTweaker v1 named
                accessible class demo/Target
                transitive-inject-interface demo/Target demo/MyDuck
                inject-interface demo/Target demo/LocalDuck
                """.trimIndent() + "\n"
            )
        }

        // Create a cached JAR and hard-link outputJar to it (mirroring Cloche's cacheExpensiveOperation)
        val cachedJar = dir.resolve("cached.jar")
        writeJar(cachedJar.toFile(), mapOf("demo/Target.class" to simpleClass("demo/Target")))
        val outputJar = dir.resolve("output.jar")
        Files.createLink(outputJar, cachedJar)

        val tweaker = GraftClassTweakerSupport.loadClassTweaker(listOf(ctFile), namedSource = true)
        val modified = GraftClassTweakerSupport.applyInterfaceInjections(outputJar, tweaker)
        assertTrue(modified)

        // outputJar has both injected interfaces
        val outInterfaces = readInterfaces(outputJar.toFile(), "demo/Target.class")
        assertEquals(listOf("demo/MyDuck", "demo/LocalDuck"), outInterfaces)

        // cachedJar must remain untouched!
        val cachedInterfaces = readInterfaces(cachedJar.toFile(), "demo/Target.class")
        assertTrue(cachedInterfaces.isEmpty(), "Hard-linked cache JAR must not be mutated in place")
    }

    @Test
    fun `loads transitive injected interfaces from dependency JARs and ignores non-transitive ones`(@TempDir dir: Path) {
        val depJar = dir.resolve("dep.jar").toFile()
        writeJar(
            depJar,
            mapOf(
                "fabric.mod.json" to """
                    {
                      "schemaVersion": 1,
                      "id": "dep",
                      "accessWidener": "dep.ct",
                      "custom": {
                        "loom:injected_interfaces": {
                          "demo/Target": ["demo/LoomTransitiveDuck"]
                        }
                      }
                    }
                """.trimIndent().toByteArray(),
                "dep.ct" to """
                    classTweaker v1 official
                    transitive-inject-interface demo/Target demo/CtTransitiveDuck
                    inject-interface demo/Target demo/CtPrivateDuck
                """.trimIndent().toByteArray(),
            )
        )

        val tweaker = GraftClassTweakerSupport.loadClassTweaker(listOf(depJar), namedSource = true)
        val injected = tweaker.getInjectedInterfaces("demo/Target").map { it.interfaceName }
        assertTrue("demo/CtTransitiveDuck" in injected, "Expected transitive .ct interface: $injected")
        assertTrue("demo/LoomTransitiveDuck" in injected, "Expected loom:injected_interfaces: $injected")
        assertFalse("demo/CtPrivateDuck" in injected, "Non-transitive interface from dep JAR must be ignored")
    }

    @Test
    fun `rewrites merged classTweaker preserving transitive-inject-interface and mapping namespace`(@TempDir dir: Path) {
        val ctFile = dir.resolve("emotes.ct").toFile().apply {
            writeText(
                """
                classTweaker v1 named
                accessible class demo/Target
                transitive-inject-interface demo/Target demo/MyDuck
                """.trimIndent() + "\n"
            )
        }
        val out = dir.resolve("emotecraft.accessWidener").toFile()
        GraftClassTweakerSupport.rewriteMergedClassTweaker(listOf(ctFile), out, namedSource = true)

        val text = out.readText()
        assertTrue(text.startsWith("classTweaker\tv1\tofficial"), text)
        assertTrue(text.contains("accessible\tclass\tdemo/Target"), text)
        assertTrue(text.contains("transitive-inject-interface\tdemo/Target\tdemo/MyDuck"), text)
    }

    private fun simpleClass(name: String): ByteArray {
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun readInterfaces(jar: File, entryName: String): List<String> {
        ZipFile(jar).use { zip ->
            val bytes = zip.getInputStream(zip.getEntry(entryName)).use { it.readBytes() }
            val node = ClassNode()
            ClassReader(bytes).accept(node, 0)
            return node.interfaces
        }
    }

    private fun writeJar(file: File, entries: Map<String, ByteArray>) {
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }
}
