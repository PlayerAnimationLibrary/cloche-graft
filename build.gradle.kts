plugins {
    `kotlin-dsl`
    `java-gradle-plugin`
    `maven-publish`
    signing
}

repositories {
    maven("https://maven.msrandom.net/repository/cloche")
    maven("https://maven.msrandom.net/repository/root")
    maven("https://maven.fabricmc.net/")
    maven("https://repo.redlance.org/public")
    gradlePluginPortal()
    mavenCentral()
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
    withSourcesJar()
    withJavadocJar()
}

tasks.named<Javadoc>("javadoc") {
    isFailOnError = false
}

dependencies {
    api(libs.cloche)
    compileOnly(libs.minecraft.codev.runs)
    compileOnly(libs.minecraft.codev.access.widener)
    compileOnly(libs.minecraft.codev.fabric)
    compileOnly(libs.minecraft.codev.forge)
    implementation(libs.fabric.classtweaker)
    api(libs.shadow)
    compileOnly(libs.machete)

    implementation(libs.asm)
    implementation(libs.asm.tree)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.tomlkt)

    testImplementation(libs.asm.util)
    testImplementation(libs.sponge.mixin)
    testImplementation(platform(libs.junit.bom))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

gradlePlugin {
    website = "https://docs.zigythebird.com/graft/intro"
    vcsUrl = "https://github.com/PlayerAnimationLibrary/cloche-graft"

    plugins {
        create("graft") {
            id = "org.redlance.graft"
            implementationClass = "org.redlance.graft.GraftPlugin"
            displayName = "Cloche Graft"
            description = "Ergonomic 2D (version x loader) project layout, native ClassTweaker interface injection, vanilla library support, and multi-loader/multi-version ShadowJar combiner for Terrarium Cloche."
            tags = listOf("minecraft", "cloche", "fabric", "neoforge", "multi-version", "shadow")
        }
    }
}

tasks.test {
    useJUnitPlatform()
}

publishing {
    repositories {
        maven {
            name = "RedlanceMinecraft"
            url = uri("https://repo.redlance.org/public")
            credentials {
                username = "dima_dencep"
                password = System.getenv("MAVEN_PASSWORD")
            }
        }
    }

    publications.withType<MavenPublication>().configureEach {
        pom {
            name.set("Cloche Graft")
            description.set("Ergonomic helper Gradle plugin for Terrarium Cloche with multi-version & multi-loader universal JAR combining, native ClassTweaker interface injection, and ASM bytecode/mixin validation.")
            url.set("https://github.com/PlayerAnimationLibrary/cloche-graft")

            developers {
                developer {
                    id.set("dima_dencep")
                    name.set("dima_dencep")
                    email.set("dima_dencep@redlance.org")
                }
                developer {
                    id.set("zigythebird")
                    name.set("ZigyTheBird")
                    email.set("imanyarandi222@gmail.com")
                }
            }

            licenses {
                license {
                    name.set("MIT")
                    url.set("https://github.com/PlayerAnimationLibrary/cloche-graft/blob/HEAD/LICENSE")
                }
            }

            scm {
                connection.set("scm:git:https://github.com/PlayerAnimationLibrary/cloche-graft.git")
                developerConnection.set("scm:git:ssh://git@github.com/PlayerAnimationLibrary/cloche-graft.git")
                url.set("https://github.com/PlayerAnimationLibrary/cloche-graft")
            }
        }
    }
}

// Maven Central rejects unsigned artifacts; local builds without a key stay unsigned
signing {
    val signingKey = System.getenv("SIGNING_KEY")
    if (!signingKey.isNullOrBlank()) {
        useInMemoryPgpKeys(signingKey, System.getenv("SIGNING_PASSWORD"))
        sign(publishing.publications)
    }
}
