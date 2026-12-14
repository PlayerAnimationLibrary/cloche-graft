package org.redlance.graft

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class GraftPluginFunctionalTest {

    @Test
    fun `configures Variant B 2D matrix, vanillaLibrary, and multi-version combine tasks`(@TempDir root: Path) {
        root.resolve("settings.gradle.kts").toFile().writeText(
            """
            rootProject.name = "graft-test"
            include("lib", "mod")
            """.trimIndent()
        )

        root.resolve("build.gradle.kts").toFile().writeText(
            """
            allprojects {
                group = "org.example"
                version = "1.0.0"
            }
            """.trimIndent()
        )

        root.resolve("lib").toFile().mkdirs()
        root.resolve("lib/build.gradle.kts").toFile().writeText(
            """
            plugins {
                id("org.redlance.graft")
            }

            graft {
                vanillaLibrary {
                    modId = "demolib"
                    minecraftVersion = "26.3"
                    fabricLoaderVersion = "0.20.1"
                }
            }
            """.trimIndent()
        )

        root.resolve("mod").toFile().mkdirs()
        root.resolve("mod/src/main/resources").toFile().mkdirs()
        root.resolve("mod/src/main/resources/demomod.mixins.json").toFile().writeText("""{"package":"org.example.mixin"}""")
        root.resolve("mod/src/pre263/resources").toFile().mkdirs()
        root.resolve("mod/src/pre263/resources/demomod-pre263.mixins.json").toFile().writeText("""{"package":"org.example.mixin.pre263"}""")
        root.resolve("mod/src/neoforge/resources").toFile().mkdirs()
        root.resolve("mod/src/neoforge/resources/demomod-neoforge.mixins.json").toFile().writeText("""{"package":"org.example.mixin.nf"}""")

        root.resolve("mod/build.gradle.kts").toFile().writeText(
            """
            import earth.terrarium.cloche.api.target.CommonTarget
            import org.redlance.graft.CommonLayerSpec

            plugins {
                id("org.redlance.graft")
            }

            lateinit var mainCommon: CommonTarget
            lateinit var nfCommon: CommonTarget
            lateinit var pre263Layer: CommonLayerSpec

            graft {
                modId = "demomod"
                expand("description" to "Demo mod")

                mainCommon = common {
                    dependencies {
                        api(graftLibrary(":lib"))
                    }
                }

                fabric {}
                nfCommon = neoforge {}

                pre263Layer = shared("pre263") {}

                version("26.3") {
                    expand("neoforge_min" to "26.3.0.3-beta")
                    fabric {
                        loaderVersion = "0.20.1"
                    }
                    neoforge {
                        loaderVersion = "26.3.0.118"
                    }
                }

                version("26.2") {
                    dependsOn(pre263Layer)
                    expand("neoforge_min" to "26.2.0.87")
                    fabric {
                        loaderVersion = "0.19.5"
                    }
                    neoforge {
                        loaderVersion = "26.2.0.87"
                    }
                }

                combine("mc263") {
                    fromVersion("26.3")
                    archiveBaseName = "demo-MC26.3"
                }

                combine("universal") {
                    fromVersions("26.2", "26.3")
                    archiveBaseName = "demo-universal"
                    fabricDepends("minecraft" to ">=26.2 <=26.3")
                    neoforgeDepends("minecraft" to "[26.2,26.4)")
                }

                junitTests("26.3:fabric")
            }

            val registeredSourceSets = extensions.getByType<JavaPluginExtension>().sourceSets.names.sorted()
            val hasTasks = listOf(
                "validateMc263Classes", "mergeMc263Metadata", "shadowJarMc263",
                "validateUniversalClasses", "mergeUniversalMetadata", "shadowJarUniversal"
            ).all { tasks.findByName(it) != null }

            tasks.register("verifyLayout") {
                doLast {
                    println("SOURCESETS=" + registeredSourceSets.joinToString(","))
                    println("TASKS=" + hasTasks)
                    println("MAIN_MIXINS=" + mainCommon.mixins.files.map { it.name }.sorted().joinToString(","))
                    println("PRE263_MIXINS=" + pre263Layer.mixins.files.map { it.name }.sorted().joinToString(","))
                    println("NF_MIXINS=" + nfCommon.mixins.files.map { it.name }.sorted().joinToString(","))
                }
            }
            """.trimIndent()
        )

        val result = GradleRunner.create()
            .withProjectDir(root.toFile())
            .withPluginClasspath()
            .withArguments(":mod:verifyLayout", "--stacktrace")
            .build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":mod:verifyLayout")?.outcome)
        assertTrue(result.output.contains("TASKS=true"), result.output)
        assertTrue(result.output.contains("MAIN_MIXINS=demomod.mixins.json"), result.output)
        assertTrue(result.output.contains("PRE263_MIXINS=demomod-pre263.mixins.json"), result.output)
        assertTrue(result.output.contains("NF_MIXINS=demomod-neoforge.mixins.json"), result.output)
        assertTrue(result.output.contains("pre263"), result.output)
        assertTrue(result.output.contains("263Fabric"), result.output)
        assertTrue(result.output.contains("263Neoforge"), result.output)
        assertTrue(result.output.contains("262Fabric"), result.output)
        assertTrue(result.output.contains("262Neoforge"), result.output)
    }

    @Test
    fun `merged metadata and SPI services take precedence over bundle configuration in ShadowJar`(@TempDir root: Path) {
        val jarsDir = root.resolve("fixtures").toFile().apply { mkdirs() }
        val fabricJar = createZip(
            jarsDir.resolve("fabric.jar"),
            mapOf(
                "fabric.mod.json" to """{"schemaVersion":1,"id":"demo","version":"1.0","depends":{"minecraft":"26.3"}}""",
                "META-INF/services/demo.Api" to "demo.FabricImpl\n",
                "demo/FabricMarker.txt" to "fabric",
            )
        )
        val neoforgeJar = createZip(
            jarsDir.resolve("neoforge.jar"),
            mapOf(
                "META-INF/neoforge.mods.toml" to """
                    modLoader="javafml"
                    loaderVersion="[1,)"
                    license="MIT"
                    [[mods]]
                    modId="demo"
                    version="1.0"
                    [[dependencies.demo]]
                    modId="minecraft"
                    type="required"
                    versionRange="[26.3,26.4)"
                """.trimIndent(),
                "META-INF/services/demo.Api" to "demo.NeoForgeImpl\n",
                "META-INF/jarjar/metadata.json" to """{"jars":[{"identifier":{"group":"g","artifact":"a"},"path":"META-INF/jarjar/a-1.jar"}]}""",
                "META-INF/jarjar/a-1.jar" to "fake-jij",
            )
        )
        val bundleJar = createZip(
            jarsDir.resolve("bundle.jar"),
            mapOf(
                "META-INF/services/demo.Api" to "demo.BundleImpl\n",
                "demo/BundleMarker.txt" to "bundle",
            )
        )

        root.resolve("settings.gradle.kts").toFile().writeText("""rootProject.name = "shadow-test"""")
        root.resolve("build.gradle.kts").toFile().writeText(
            """
            import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
            import org.redlance.graft.tasks.GraftMergeMetadataTask
            import org.redlance.graft.tasks.GraftValidateClassesTask

            plugins {
                id("org.redlance.graft")
            }

            val bundleCfg = configurations.create("bundleCfg")
            dependencies {
                add("bundleCfg", files("${bundleJar.absolutePath.replace("\\", "/")}"))
            }

            val validateClasses = tasks.register<GraftValidateClassesTask>("validateDemoClasses") {
                targetJars.put("26.3:fabric", file("${fabricJar.absolutePath.replace("\\", "/")}"))
                targetJars.put("26.3:neoforge", file("${neoforgeJar.absolutePath.replace("\\", "/")}"))
                inputJarFiles.from(
                    file("${fabricJar.absolutePath.replace("\\", "/")}"),
                    file("${neoforgeJar.absolutePath.replace("\\", "/")}"),
                )
                targetNames.addAll("26.3:fabric", "26.3:neoforge")
                reportFile.set(layout.buildDirectory.file("validate-report.txt"))
            }

            val mergeMeta = tasks.register<GraftMergeMetadataTask>("mergeDemoMeta") {
                modId.set("demo")
                fabricJars.from(file("${fabricJar.absolutePath.replace("\\", "/")}"))
                neoforgeJars.from(file("${neoforgeJar.absolutePath.replace("\\", "/")}"))
                bundleJars.from(bundleCfg)
                fabricDependsOverrides.put("minecraft", ">=26.2 <=26.3")
                neoforgeDependsOverrides.put("minecraft", "[26.2,26.4)")
                outputDir.set(layout.buildDirectory.dir("merged-meta"))
            }

            tasks.register<ShadowJar>("testCombinedShadow") {
                dependsOn(validateClasses, mergeMeta)
                configurations.set(listOf(bundleCfg))
                from(mergeMeta.map { it.outputDir })
                from(zipTree(file("${fabricJar.absolutePath.replace("\\", "/")}"))) {
                    exclude("fabric.mod.json", "META-INF/services/**")
                }
                from(zipTree(file("${neoforgeJar.absolutePath.replace("\\", "/")}"))) {
                    exclude("META-INF/neoforge.mods.toml", "META-INF/jarjar/metadata.json", "META-INF/services/**")
                }
                archiveBaseName.set("combined")
                archiveClassifier.set("")
                duplicatesStrategy = DuplicatesStrategy.EXCLUDE
                filesMatching("META-INF/jarjar/*.jar") {
                    path = path.replace("META-INF/jarjar/", "META-INF/jars/")
                    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
                }
            }
            """.trimIndent()
        )

        val result = GradleRunner.create()
            .withProjectDir(root.toFile())
            .withPluginClasspath()
            .withArguments("testCombinedShadow", "--stacktrace")
            .build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":testCombinedShadow")?.outcome)

        val outJar = root.resolve("build/libs/combined.jar").toFile()
        assertTrue(outJar.isFile, "Expected combined.jar to exist")
        java.util.zip.ZipFile(outJar).use { zip ->
            val serviceEntry = zip.getEntry("META-INF/services/demo.Api")
            assertTrue(serviceEntry != null, "Expected META-INF/services/demo.Api")
            val serviceLines = zip.getInputStream(serviceEntry!!).bufferedReader().readLines().filter(String::isNotBlank)
            assertEquals(listOf("demo.FabricImpl", "demo.NeoForgeImpl", "demo.BundleImpl"), serviceLines)

            val modJson = zip.getInputStream(zip.getEntry("fabric.mod.json")).bufferedReader().readText()
            assertTrue(modJson.contains(">=26.2 <=26.3"), modJson)

            val modsToml = zip.getInputStream(zip.getEntry("META-INF/neoforge.mods.toml")).bufferedReader().readText()
            assertTrue(modsToml.contains("[26.2,26.4)"), modsToml)

            assertTrue(zip.getEntry("META-INF/jars/a-1.jar") != null, "Expected JiJ JAR relocated to META-INF/jars/")
            assertTrue(zip.getEntry("demo/BundleMarker.txt") != null, "Expected bundle content")
            assertTrue(zip.getEntry("demo/FabricMarker.txt") != null, "Expected fabric content")
        }
    }

    @Test
    fun `publishes a combined JAR under its own artifactId with the sources of the selected targets`(@TempDir root: Path) {
        writePublishingProject(root, extraScript = "")

        val result = GradleRunner.create()
            .withProjectDir(root.toFile())
            .withPluginClasspath()
            .withArguments("verifyPublication", "sourcesJarMc263", "--stacktrace")
            .build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":verifyPublication")?.outcome)
        assertTrue(result.output.contains("ARTIFACT_ID=demo-mc263"), result.output)
        assertTrue(result.output.contains("ARTIFACTS=[:jar, sources:jar]"), result.output)
        assertTrue(result.output.contains("DESCRIPTION=Demo"), result.output)

        val sourcesJar = root.resolve("build/libs/publish-test-mc263-1.0.0-sources.jar").toFile()
        val javaEntries = java.util.zip.ZipFile(sourcesJar).use { zip ->
            zip.entries().asSequence().map { it.name }.filter { it.endsWith(".java") }.sorted().toList()
        }
        assertEquals(
            listOf("org/example/Common.java", "org/example/F263.java", "org/example/FabricOnly.java", "org/example/V263.java"),
            javaEntries,
        )
    }

    @Test
    fun `keeps Cloche's artifactId rule in subprojects that inherit the flag`(@TempDir root: Path) {
        writePublishingProject(root, extraScript = "")
        root.resolve("settings.gradle.kts").toFile().appendText("\ninclude(\"child\")\n")
        root.resolve("child").toFile().mkdirs()
        root.resolve("child/build.gradle.kts").toFile().writeText(
            """
            plugins {
                id("org.redlance.graft")
                `maven-publish`
            }

            publishing {
                publications {
                    register<MavenPublication>("custom") {
                        artifactId = "other"
                    }
                }
            }
            """.trimIndent()
        )

        val result = GradleRunner.create()
            .withProjectDir(root.toFile())
            .withPluginClasspath()
            .withArguments("help")
            .buildAndFail()

        assertTrue(result.output.contains("artifactId 'other' set for publication 'custom' in project ':child'"), result.output)
    }

    @Test
    fun `leaves the rule to Cloche in a subproject that sets the flag itself`(@TempDir root: Path) {
        writePublishingProject(root, extraScript = "")
        root.resolve("settings.gradle.kts").toFile().appendText("\ninclude(\"child\")\n")
        root.resolve("child").toFile().mkdirs()
        root.resolve("child/gradle.properties").toFile().writeText("earth.terrarium.cloche.allow-maven-artifact-id=true\n")
        root.resolve("child/build.gradle.kts").toFile().writeText(
            """
            plugins {
                id("org.redlance.graft")
                `maven-publish`
            }

            publishing {
                publications {
                    register<MavenPublication>("custom") {
                        artifactId = "other"
                    }
                }
            }
            """.trimIndent()
        )

        val result = GradleRunner.create()
            .withProjectDir(root.toFile())
            .withPluginClasspath()
            .withArguments("help")
            .build()

        assertTrue(result.output.contains("WARNING: artifactId set for publication 'custom' in project ':child'"), result.output)
    }

    @Test
    fun `exempts the combined JAR of a Graft subproject under a publishing parent`(@TempDir root: Path) {
        writePublishingProject(root, extraScript = "")
        root.resolve("settings.gradle.kts").toFile().appendText("\ninclude(\"child\")\n")
        root.resolve("child").toFile().mkdirs()
        root.resolve("child/build.gradle.kts").toFile().writeText(
            """
            plugins {
                id("org.redlance.graft")
            }

            group = "org.example"
            version = "1.0.0"

            graft {
                modId = "childmod"
                common {}
                fabric {}

                version("26.3") {
                    fabric {
                        loaderVersion = "0.20.1"
                    }
                }

                version("26.2") {
                    fabric {
                        loaderVersion = "0.19.5"
                    }
                }

                combine("merged") {
                    fromVersion("26.3")
                    publish("child-merged")
                }
            }
            """.trimIndent()
        )

        val result = GradleRunner.create()
            .withProjectDir(root.toFile())
            .withPluginClasspath()
            .withArguments("help")
            .build()

        assertTrue(result.output.contains("WARNING: artifactId set for publication 'merged' in project ':child'"), result.output)
    }

    @Test
    fun `keeps Cloche's artifactId rule for publications other than combined JARs`(@TempDir root: Path) {
        writePublishingProject(
            root,
            extraScript = """
            configure<PublishingExtension> {
                publications {
                    register<MavenPublication>("custom") {
                        artifactId = "other"
                    }
                }
            }
            """.trimIndent(),
        )

        val result = GradleRunner.create()
            .withProjectDir(root.toFile())
            .withPluginClasspath()
            .withArguments("help")
            .buildAndFail()

        assertTrue(result.output.contains("artifactId 'other' set for publication 'custom'"), result.output)
    }

    @Test
    fun `schedules Fabric prepareRun with unbuilt project dependency and keeps loader deps out of POM`(@TempDir root: Path) {
        root.resolve("settings.gradle.kts").toFile().writeText(
            """
            rootProject.name = "graft-clean-test"
            include("core", "mod")
            """.trimIndent()
        )
        root.resolve("build.gradle.kts").toFile().writeText(
            """
            allprojects {
                group = "org.example"
                version = "1.0.0"
            }
            """.trimIndent()
        )

        root.resolve("core/src/main/java/org/example").toFile().mkdirs()
        root.resolve("core/src/main/java/org/example/CoreApi.java").toFile()
            .writeText("package org.example; public class CoreApi {}")
        root.resolve("core/build.gradle.kts").toFile().writeText("plugins { `java-library` }")

        root.resolve("mod/src/main/java/org/example").toFile().mkdirs()
        root.resolve("mod/src/main/java/org/example/ModMain.java").toFile()
            .writeText("package org.example; public class ModMain { CoreApi api; }")
        root.resolve("mod/build.gradle.kts").toFile().writeText(
            """
            plugins {
                id("org.redlance.graft")
                `maven-publish`
            }

            graft {
                modId = "demomod"

                common {
                    dependencies {
                        api(project(":core"))
                    }
                }

                fabric {}
                neoforge {}

                version("26.3") {
                    fabric {
                        loaderVersion = "0.20.1"
                        fabricApi = "0.160.5"
                    }
                    neoforge {
                        loaderVersion = "26.3.0.118"
                    }
                }

                version("26.2") {
                    fabric {
                        loaderVersion = "0.19.5"
                        fabricApi = "0.160.0"
                    }
                    neoforge {
                        loaderVersion = "26.2.0.88"
                    }
                }
            }

            publishing {
                publications {
                    register<MavenPublication>("mod") {
                        from(components["java"])
                    }
                }
            }
            """.trimIndent()
        )

        val dryRun = GradleRunner.create()
            .withProjectDir(root.toFile())
            .withPluginClasspath()
            .withArguments(":mod:prepareRun263FabricClient", "--dry-run", "--stacktrace")
            .build()

        assertTrue(dryRun.output.contains(":core:jar SKIPPED"), dryRun.output)
        assertTrue(dryRun.output.contains(":mod:write263FabricRemapClasspath SKIPPED"), dryRun.output)
        assertTrue(dryRun.output.contains(":mod:extract263FabricNatives SKIPPED"), dryRun.output)
        assertTrue(dryRun.output.contains(":mod:prepareRun263FabricClient SKIPPED"), dryRun.output)

        val pomRun = GradleRunner.create()
            .withProjectDir(root.toFile())
            .withPluginClasspath()
            .withArguments(":mod:generatePomFileForModPublication", "--stacktrace")
            .build()

        assertEquals(TaskOutcome.SUCCESS, pomRun.task(":mod:generatePomFileForModPublication")?.outcome)
        val pom = root.resolve("mod/build/publications/mod/pom-default.xml").toFile().readText()
        assertTrue(pom.contains("<artifactId>core</artifactId>"), pom)
        assertTrue(!pom.contains("fabric-loader"), pom)
        assertTrue(!pom.contains("fabric-api"), pom)
        assertTrue(!pom.contains("neoforge"), pom)
    }

    private fun writePublishingProject(root: Path, extraScript: String) {
        val sources = mapOf(
            "src/main/java/org/example/Common.java" to "package org.example; class Common {}",
            "src/fabric/java/org/example/FabricOnly.java" to "package org.example; class FabricOnly {}",
            "src/26.3/common/java/org/example/V263.java" to "package org.example; class V263 {}",
            "src/26.3/fabric/java/org/example/F263.java" to "package org.example; class F263 {}",
            "src/26.2/common/java/org/example/V262.java" to "package org.example; class V262 {}",
        )
        for ((path, content) in sources) {
            root.resolve(path).toFile().apply { parentFile.mkdirs() }.writeText(content)
        }

        root.resolve("settings.gradle.kts").toFile().writeText("""rootProject.name = "publish-test"""")
        root.resolve("build.gradle.kts").toFile().writeText(
            """
            plugins {
                id("org.redlance.graft")
            }

            group = "org.example"
            version = "1.0.0"

            graft {
                modId = "demomod"
                common {}
                fabric {}

                version("26.3") {
                    fabric {
                        loaderVersion = "0.20.1"
                    }
                }

                version("26.2") {
                    fabric {
                        loaderVersion = "0.19.5"
                    }
                }

                combine("mc263") {
                    fromVersion("26.3")
                    publish("demo-mc263") {
                        pom {
                            description = "Demo"
                        }
                    }
                }
            }

            $extraScript

            val publication = graft.combined("mc263").publication!!.get()

            tasks.register("verifyPublication") {
                val artifacts = publication.artifacts.map { "${'$'}{it.classifier ?: ""}:${'$'}{it.extension}" }.sorted()
                val description = publication.pom.description.get()
                doLast {
                    println("ARTIFACT_ID=" + publication.artifactId)
                    println("ARTIFACTS=" + artifacts)
                    println("DESCRIPTION=" + description)
                }
            }
            """.trimIndent()
        )
    }

    private fun createZip(file: java.io.File, entries: Map<String, String>): java.io.File {
        java.util.zip.ZipOutputStream(file.outputStream()).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(java.util.zip.ZipEntry(name))
                zos.write(content.toByteArray())
                zos.closeEntry()
            }
        }
        return file
    }
}
