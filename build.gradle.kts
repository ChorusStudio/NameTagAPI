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
