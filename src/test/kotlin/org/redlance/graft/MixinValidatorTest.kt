package org.redlance.graft

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.redlance.graft.tasks.GraftValidateClassesTask
import java.io.File
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MixinValidatorTest {

    @Test
    fun `allows loader-only mixin present across all versions of that loader`(@TempDir dir: Path) {
        val f262 = zip(
            dir.resolve("f262.jar").toFile(),
            mapOf(
                "fabric.mod.json" to """{"id":"demo","mixins":["demo-common.mixins.json"]}""",
                "demo-common.mixins.json" to """{"package":"demo.mixin","mixins":["CommonMixin"]}""",
            )
        )
        val f263 = zip(
            dir.resolve("f263.jar").toFile(),
            mapOf(
                "fabric.mod.json" to """{"id":"demo","mixins":["demo-common.mixins.json"]}""",
                "demo-common.mixins.json" to """{"package":"demo.mixin","mixins":["CommonMixin"]}""",
            )
        )
        val n262 = zip(
            dir.resolve("n262.jar").toFile(),
            mapOf(
                "META-INF/neoforge.mods.toml" to """
                    [[mixins]]
                    config = "demo-common.mixins.json"
                    [[mixins]]
                    config = "demo-neo.mixins.json"
                """.trimIndent(),
                "demo-common.mixins.json" to """{"package":"demo.mixin","mixins":["CommonMixin"]}""",
                "demo-neo.mixins.json" to """{"package":"demo.neo.mixin","mixins":["NeoMixin"]}""",
            )
        )
        val n263 = zip(
            dir.resolve("n263.jar").toFile(),
            mapOf(
                "META-INF/neoforge.mods.toml" to """
                    [[mixins]]
                    config = "demo-common.mixins.json"
                    [[mixins]]
                    config = "demo-neo.mixins.json"
                """.trimIndent(),
                "demo-common.mixins.json" to """{"package":"demo.mixin","mixins":["CommonMixin"]}""",
                "demo-neo.mixins.json" to """{"package":"demo.neo.mixin","mixins":["NeoMixin"]}""",
            )
        )

        val issues = GraftValidateClassesTask.validateMixinConfigs(
            jars = mapOf("26.2:fabric" to f262, "26.3:fabric" to f263, "26.2:neoforge" to n262, "26.3:neoforge" to n263),
            loaders = mapOf("26.2:fabric" to "fabric", "26.3:fabric" to "fabric", "26.2:neoforge" to "neoforge", "26.3:neoforge" to "neoforge"),
            mcVersions = mapOf("26.2:fabric" to "26.2", "26.3:fabric" to "26.3", "26.2:neoforge" to "26.2", "26.3:neoforge" to "26.3"),
        )
        assertTrue(issues.isEmpty(), "Expected no issues, got: $issues")
    }

    @Test
    fun `flags version-specific mixin config missing plugin`(@TempDir dir: Path) {
        val f262 = zip(
            dir.resolve("f262.jar").toFile(),
            mapOf(
                "fabric.mod.json" to """{"id":"demo","mixins":["demo-common.mixins.json"]}""",
                "demo-common.mixins.json" to """{"package":"demo.mixin","mixins":["CommonMixin"]}""",
            )
        )
        val f263 = zip(
            dir.resolve("f263.jar").toFile(),
            mapOf(
                "fabric.mod.json" to """{"id":"demo","mixins":["demo-common.mixins.json","demo-26_3.mixins.json"]}""",
                "demo-common.mixins.json" to """{"package":"demo.mixin","mixins":["CommonMixin"]}""",
                "demo-26_3.mixins.json" to """{"package":"demo.v263.mixin","mixins":["NewMixin"]}""",
            )
        )

        val issues = GraftValidateClassesTask.validateMixinConfigs(
            jars = mapOf("26.2:fabric" to f262, "26.3:fabric" to f263),
            loaders = mapOf("26.2:fabric" to "fabric", "26.3:fabric" to "fabric"),
            mcVersions = mapOf("26.2:fabric" to "26.2", "26.3:fabric" to "26.3"),
        )
        assertEquals(1, issues.size, "Expected 1 issue, got: $issues")
        assertTrue(issues.single().contains("demo-26_3.mixins.json"), issues.single())
        assertTrue(issues.single().contains("plugin"), issues.single())
    }

    @Test
    fun `allows version-specific mixin config guarded by IMixinConfigPlugin`(@TempDir dir: Path) {
        val f262 = zip(
            dir.resolve("f262.jar").toFile(),
            mapOf(
                "fabric.mod.json" to """{"id":"demo","mixins":["demo-common.mixins.json"]}""",
                "demo-common.mixins.json" to """{"package":"demo.mixin","mixins":["CommonMixin"]}""",
            )
        )
        val f263 = zip(
            dir.resolve("f263.jar").toFile(),
            mapOf(
                "fabric.mod.json" to """{"id":"demo","mixins":["demo-common.mixins.json","demo-26_3.mixins.json"]}""",
                "demo-common.mixins.json" to """{"package":"demo.mixin","mixins":["CommonMixin"]}""",
                "demo-26_3.mixins.json" to """{"package":"demo.v263.mixin","plugin":"demo.Mc263MixinPlugin","mixins":["NewMixin"]}""",
            )
        )

        val issues = GraftValidateClassesTask.validateMixinConfigs(
            jars = mapOf("26.2:fabric" to f262, "26.3:fabric" to f263),
            loaders = mapOf("26.2:fabric" to "fabric", "26.3:fabric" to "fabric"),
            mcVersions = mapOf("26.2:fabric" to "26.2", "26.3:fabric" to "26.3"),
        )
        assertTrue(issues.isEmpty(), "Expected no issues when plugin is present, got: $issues")
    }

    @Test
    fun `flags conflicting contents in same-name mixin config across targets`(@TempDir dir: Path) {
        val f262 = zip(
            dir.resolve("f262.jar").toFile(),
            mapOf(
                "fabric.mod.json" to """{"id":"demo","mixins":["demo.mixins.json"]}""",
                "demo.mixins.json" to """{"package":"demo.mixin","mixins":["OldMixin"]}""",
            )
        )
        val f263 = zip(
            dir.resolve("f263.jar").toFile(),
            mapOf(
                "fabric.mod.json" to """{"id":"demo","mixins":["demo.mixins.json"]}""",
                "demo.mixins.json" to """{"package":"demo.mixin","mixins":["NewMixin"]}""",
            )
        )

        val issues = GraftValidateClassesTask.validateMixinConfigs(
            jars = mapOf("26.2:fabric" to f262, "26.3:fabric" to f263),
            loaders = mapOf("26.2:fabric" to "fabric", "26.3:fabric" to "fabric"),
            mcVersions = mapOf("26.2:fabric" to "26.2", "26.3:fabric" to "26.3"),
        )
        assertEquals(1, issues.size, "Expected 1 conflict issue, got: $issues")
        assertTrue(issues.single().contains("demo.mixins.json"), issues.single())
    }

    private fun zip(file: File, entries: Map<String, String>): File {
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray())
                zos.closeEntry()
            }
        }
        return file
    }
}
