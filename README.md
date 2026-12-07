# Cloche Graft (`org.redlance.graft`)

Ergonomic helper Gradle plugin for [Terrarium Cloche](https://github.com/terrarium-earth/cloche).

**Documentation:** [docs.zigythebird.com/graft/intro](https://docs.zigythebird.com/graft/intro) (includes a full guide to Terrarium Cloche fundamentals, Graft setup, shared layers, universal JARs, and DSL reference).

## Features

- **2D (`version × loader`) source layout** without boilerplate:
  ```text
  src/
  ├── main/             # shared across all versions and loaders
  ├── fabric/           # shared across all Fabric versions
  ├── neoforge/         # shared across all NeoForge versions
  ├── 26.2/
  │   ├── common/       # MC 26.2 shared (Fabric + NeoForge)
  │   ├── fabric/       # Fabric 26.2 only
  │   └── neoforge/     # NeoForge 26.2 only
  ├── 26.3/
  │   ├── common/       # MC 26.3 shared (Fabric + NeoForge)
  │   ├── fabric/       # Fabric 26.3 only
  │   └── neoforge/     # NeoForge 26.3 only
  └── test/             # JUnit tests wired to a chosen Cloche target
  ```
- **Native Fabric `class-tweaker` support** (`.classtweaker` / `.ct` / `.accesswidener`, `official` and `named` headers, `inject-interface` / `transitive-inject-interface` + transitive `loom:injected_interfaces` from dependencies): hooks directly into Cloche's `AccessWiden` pass using Fabric's official `ClassTweaker.createClassVisitor` and preserves all directives in `MergeAccessWideners`.
- **Intermediate shared layers (`shared("...")` + `dependsOn(...)`)** analogous to Kotlin Multiplatform's `nonWebMain`, allowing any subset of Minecraft versions (e.g. `pre263` for `26.1` + `26.2`, `mc262Plus` for `26.2` + `26.3`) to share code, mixins, and JiJ includes while Cloche builds each layer's API stub strictly from the intersection of its dependent targets.
- **Static `fabric.mod.json` & `neoforge.mods.toml` with `expand`** (including built-in `${graft_fabric_mixins}` and `${graft_neoforge_mixins}` placeholders automatically populated from each target's inherited `mixins.from(...)` layers).
- **Combined JARs built around `ShadowJar`** — across loaders (`26.3:fabric + 26.3:neoforge`), across Minecraft versions (`26.2 + 26.3`), or both in a single universal JAR:
  - ASM bytecode & mixin config validation (`GraftValidateClassesTask`) to catch binary-incompatible duplicate `.class` files, conflicting `*.mixins.json` contents, and version-specific `*.mixins.json` configs missing an `IMixinConfigPlugin` (`"plugin"`).
  - Smart metadata merger (`GraftMergeMetadataTask`) for `fabric.mod.json`, `META-INF/neoforge.mods.toml`, `META-INF/jarjar/metadata.json` (`jarjar/` → `jars/`), deduplicated `META-INF/services/**`, Access Wideners, and Access Transformers.
  - Optional automatic [Machete](https://repo.redlance.org/public) (`OptimizeJarsTask`) integration when `org.redlance.dima_dencep.gradle.machete` is applied.
  - `publish("<artifactId>")` publishes the combined JAR, with a sources JAR of the selected targets, as its own Maven publication under any artifactId; Graft keeps Cloche's artifactId rule for every other publication.
- **`vanillaLibrary { ... }`** mode for shared Minecraft libraries (single-target Fabric without `fabric.mod.json`, exposing a clean loader/version-agnostic `libraryElements` variant without `fabric-loader`).

## Usage

### Multi-version, multi-loader mod

```kotlin
plugins {
    id("org.redlance.graft") version "0.1.0"
    // Optional: id("org.redlance.dima_dencep.gradle.machete") version "2.0.0"
}

graft {
    modId = "emotecraft"
    expand("description" to project.property("mod_description")!!)

    common {
        accessWideners.from("src/main/resources/emotes.ct")
        mixins.from("src/main/resources/emotecraft-arch.mixins.json")
        dependencies {
            api(graftLibrary(":emotesMc")) { excludeMinecraftLibs() }
        }
        includes {
            include(libs.concentus) { isTransitive = false }
        }
    }

    fabric {
        includes {
            include("org.redlance.dima_dencep.mods:TranslationFallbacksFabric:${libs.versions.translationfallbacks.get()}")
        }
    }

    neoforge {
        mixins.from("src/neoforge/resources/emotecraft-neo.mixins.json")
    }

    version("26.3") {
        expand("playeranimlib_min" to "1.2.7+mc.26.3", "neoforge_min" to "26.3.0.3-beta")
        fabric {
            loaderVersion = libs.versions.fabricloader
            fabricApi = libs.versions.fabricapi
        }
        neoforge {
            loaderVersion = libs.versions.neoforge
        }
    }

    version("26.2") {
        expand("playeranimlib_min" to "1.2.6+mc.26.2", "neoforge_min" to "26.2.0.87")
        fabric {
            loaderVersion = libs.versions.fabricloader262
            fabricApi = libs.versions.fabricapi262
        }
        neoforge {
            loaderVersion = libs.versions.neoforge262
        }
    }

    // Per-version combined Fabric+NeoForge JARs
    val jar263 = combine("mc263") {
        fromVersion("26.3")
        bundle(commonModule)
        archiveBaseName = "emotecraft-for-MC26.3"
    }

    // Or a single multi-version + multi-loader JAR
    val universal = combine("universal") {
        fromVersions("26.2", "26.3")
        bundle(commonModule)
        archiveBaseName = "emotecraft-universal"
        fabricDepends("minecraft" to ">=26.2 <=26.3")
        neoforgeDepends("minecraft" to "[26.2,26.4)")
    }

    junitTests("26.3:fabric")
}
```

### Vanilla Minecraft library (`:emotesMc`)

```kotlin
plugins {
    id("org.redlance.graft") version "0.1.0"
}

graft {
    vanillaLibrary {
        modId = "emotesmc"
        minecraftVersion = libs.versions.minecraft
        fabricLoaderVersion = libs.versions.fabricloader

        compileOnly("org.jetbrains:annotations:26.0.2")
        api(project(":emotesServer")) {
            excludeMinecraftLibs()
        }
    }
}
```
