package org.redlance.graft

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.redlance.graft.tasks.GraftValidateClassesTask
import java.io.File
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BytecodeValidatorTest {

    private fun buildClassBytes(
        internalName: String,
        targetOwner: String,
        targetMethod: String,
        targetDesc: String,
    ): ByteArray {
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "run", "()V", null, null)
        mv.visitCode()
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, targetOwner, targetMethod, targetDesc, false)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun writeJar(file: File, entries: Map<String, ByteArray>): File {
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return file
    }

    @Test
    fun `identical common classes pass validation`(@TempDir dir: Path) {
        val bytes = buildClassBytes("com/example/Common", "com/example/Api", "hello", "()V")
        val jar262 = writeJar(dir.resolve("26.2.jar").toFile(), mapOf("com/example/Common.class" to bytes))
        val jar263 = writeJar(dir.resolve("26.3.jar").toFile(), mapOf("com/example/Common.class" to bytes))

        val conflicts = GraftValidateClassesTask.validateTargetJars(
            linkedMapOf("26.2:fabric" to jar262, "26.3:fabric" to jar263)
        )
        assertTrue(conflicts.isEmpty(), "Expected no conflicts, got $conflicts")
    }

    @Test
    fun `different ABI references across versions are detected`(@TempDir dir: Path) {
        val bytes262 = buildClassBytes(
            "com/example/Renderer",
            "com/mojang/blaze3d/pipeline/RenderPipeline",
            "bind",
            "()V",
        )
        val bytes263 = buildClassBytes(
            "com/example/Renderer",
            "com/mojang/renderpearl/api/pipeline/RenderPipeline",
            "bind",
            "()V",
        )
        val jar262 = writeJar(dir.resolve("26.2.jar").toFile(), mapOf("com/example/Renderer.class" to bytes262))
        val jar263 = writeJar(dir.resolve("26.3.jar").toFile(), mapOf("com/example/Renderer.class" to bytes263))

        val conflicts = GraftValidateClassesTask.validateTargetJars(
            linkedMapOf("26.2:fabric" to jar262, "26.3:fabric" to jar263)
        )
        assertEquals(1, conflicts.size)
        assertEquals("com/example/Renderer.class", conflicts.single().classPath)
        assertTrue(conflicts.single().differences.any { it.contains("renderpearl") && it.contains("blaze3d") })
    }

    @Test
    fun `distinct version-specific SPI classes do not conflict`(@TempDir dir: Path) {
        val compat262 = buildClassBytes("com/example/Compat262", "net/minecraft/util/Util", "open", "()V")
        val compat263 = buildClassBytes("com/example/Compat263", "com/mojang/blaze3d/Blaze3D", "open", "()V")
        val jar262 = writeJar(dir.resolve("26.2.jar").toFile(), mapOf("com/example/Compat262.class" to compat262))
        val jar263 = writeJar(dir.resolve("26.3.jar").toFile(), mapOf("com/example/Compat263.class" to compat263))

        val conflicts = GraftValidateClassesTask.validateTargetJars(
            linkedMapOf("26.2:fabric" to jar262, "26.3:fabric" to jar263)
        )
        assertTrue(conflicts.isEmpty())
    }
}
