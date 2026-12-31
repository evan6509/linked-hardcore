plugins {
    // Use the non-obfuscated plugin for Minecraft 26.x.
    id("net.fabricmc.fabric-loom") version "1.20.2"
}

// For the current MC line (26.x) there is NO yarn and no separate mappings
// artifact: Loom auto-detects that the game jar ships with Mojang's official
// mappings baked in. Do not add a `mappings` block.
repositories {
    maven("https://maven.fabricmc.net/")
    maven("https://api.modrinth.com/maven")
    maven("https://repo.papermc.io/repository/maven-public/")
    mavenCentral()
}

// The default tuple and artifact path remain compatible with the Docker installer.
data class FabricTarget(val api: String, val loader: String, val proxy: String, val minecraft: String)
val targets = mapOf(
    "26.2" to FabricTarget("0.156.0+26.2", "0.19.3", "v2.12.0", "~26.2"),
    "26.3" to FabricTarget("0.165.0+26.3", "0.19.3", "v2.12.0", "~26.3"),
    "26.4" to FabricTarget("0.169.4+26.4", "0.20.1", "v2.13.0", "26.4"),
    "26.4.1" to FabricTarget("0.170.1+26.4.1", "0.20.1", "v2.13.0", "26.4.1"),
)
val minecraftTarget = providers.gradleProperty("minecraft_version").get()
val target = targets[minecraftTarget]
    ?: error("Unsupported Minecraft target: $minecraftTarget (choose from ${targets.keys})")
mapOf(
    "fabric_api_version" to target.api,
    "loader_version" to target.loader,
    "fabricproxy_lite_version" to target.proxy,
).forEach { (key, expected) ->
    require(providers.gradleProperty(key).orElse(expected).get() == expected) {
        "Minecraft $minecraftTarget requires $key=$expected"
    }
}
// Isolate compiled classes, test reports and resources when switching targets.
if (minecraftTarget != "26.2") {
    layout.buildDirectory.set(layout.projectDirectory.dir("build/$minecraftTarget"))
    tasks.withType<Jar>().configureEach {
        archiveBaseName.set("fabric-mod-mc$minecraftTarget")
    }
}

dependencies {
    testImplementation("org.mockito:mockito-core:5.15.2")
    // Exercise the actual wire sender/receiver together; production modules stay independent.
    testImplementation(project(":velocity-plugin"))
    testImplementation("com.velocitypowered:velocity-api:${property("velocity_version")}")
    minecraft("com.mojang:minecraft:$minecraftTarget")
    implementation("net.fabricmc:fabric-loader:${target.loader}")
    implementation("net.fabricmc.fabric-api:fabric-api:${target.api}")

    // FabricProxy-Lite — bundled into THIS jar (Jar-in-Jar) so the operator only
    // drops one jar into each server's mods/ folder. It still runs as its own mod
    // at runtime. MIT license permits redistribution. Version pinned here on purpose:
    // this repo owns bumping it when the target MC version changes.
    implementation("maven.modrinth:fabricproxy-lite:${target.proxy}")
    include("maven.modrinth:fabricproxy-lite:${target.proxy}")
}

loom {
    mods {
        create("linkedhardcore") {
            sourceSet(sourceSets.main.get())
        }
    }
}

tasks.named<ProcessResources>("processResources") {
    val version = project.version.toString()
    inputs.property("version", version)
    inputs.property("minecraftPredicate", target.minecraft)
    inputs.property("fabricApiVersion", target.api)
    inputs.property("loaderVersion", target.loader)
    filesMatching("fabric.mod.json") {
        expand("version" to version,
            "minecraft" to target.minecraft,
            "fabricApi" to ">=${target.api}",
            "loader" to ">=${target.loader}")
    }
}

java {
    withSourcesJar()
}
