plugins {
    alias(libs.plugins.fabric.loom)
    `maven-publish`
}

version = providers.gradleProperty("mod_version").get()
group = providers.gradleProperty("maven_group").get()

base {
    archivesName.set(providers.gradleProperty("archives_base_name"))
}

dependencies {
    minecraft(libs.minecraft)
    mappings(loom.officialMojangMappings())
    modImplementation(libs.fabric.loader)
    modImplementation(libs.fabric.api)
}

// A separate test mod keeps the dedicated server and its world out of normal runs and builds.
val integration = sourceSets.create("integration") {
    java.srcDir("src/test/integration/java")
    resources.srcDir("src/test/integration/resources")
    compileClasspath += sourceSets.main.get().compileClasspath + sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().runtimeClasspath
}
val integrationDir = layout.buildDirectory.dir("integration-server")
val acceptedEula = layout.projectDirectory.file("run/eula.txt")
loom {
    accessWidenerPath.set(file("src/main/resources/nametagapi.accesswidener"))
    runs {
        register("integrationServer") {
            server()
            sourceSet.set(integration.name)
            runDirectory.set(integrationDir)
            generateRunConfig.set(false)
            systemProperties.put("jdk.net.hosts.file", integrationDir.map { it.file("hosts").asFile.absolutePath })
            systemProperties.put("minecraft.api.discovery.host", "http://127.0.0.1:1")
            task {
                dependsOn(integration.classesTaskName)
                javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
                inputs.file(acceptedEula)
                val eula = acceptedEula.asFile
                val dir = integrationDir.get().asFile
                doFirst {
                    check(eula.readLines().any { it.trim() == "eula=true" }) { "Expected an accepted run/eula.txt" }
                    dir.mkdirs()
                    eula.copyTo(dir.resolve("eula.txt"), overwrite = true)
                    dir.resolve("hosts").writeText("127.0.0.1 localhost\n")
                    dir.resolve("result.txt").writeText("NOT_RUN")
                    dir.resolve("server.properties").writeText(
                        """
                        server-ip=127.0.0.1
                        server-port=0
                        online-mode=false
                        enforce-secure-profile=false
                        level-type=minecraft:flat
                        generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}
                        generate-structures=false
                        view-distance=2
                        simulation-distance=2
                        """.trimIndent()
                    )
                }
                doLast {
                    check(dir.resolve("result.txt").readText() == "PASSED") {
                        "NameTagAPI integration failed. See build/integration-server/logs/latest.log"
                    }
                }
            }
        }
    }
}

tasks.named<ProcessResources>("processResources") {
    filteringCharset = "UTF-8"

    val tokens = mapOf(
        "version" to version.toString(),
        "minecraft_version" to libs.versions.minecraft.get(),
        "loader_version" to libs.versions.fabric.loader.get(),
    )
    inputs.properties(tokens)
    filesMatching("fabric.mod.json") {
        expand(tokens)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(21)
}

java {
    withSourcesJar()
}

tasks.named<Jar>("jar") {
    val archivesName = base.archivesName.get()
    from("LICENSE.txt") {
        rename { "${it}_$archivesName" }
    }
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
        }
    }
}
