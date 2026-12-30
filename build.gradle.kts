plugins {
    java
}

group = "dev.linkedhardcore"
version = providers.gradleProperty("mod_version").get()
require(version.toString().matches(Regex("""[0-9]+\.[0-9]+\.[0-9]+"""))) {
    "mod_version must be a numeric major.minor.patch version"
}

subprojects {
    apply(plugin = "java")
    sourceSets.named("main") { java.srcDir(rootProject.file("common/src/main/java")) }

    group = rootProject.group
    version = rootProject.version

    java {
        // MC 26.2 / Velocity 4.0 / FabricProxy-Lite 2.12 all require Java 25.
        sourceCompatibility = JavaVersion.VERSION_25
        targetCompatibility = JavaVersion.VERSION_25
    }

    tasks.withType<JavaCompile>().configureEach {
        options.release.set(25)
        options.encoding = "UTF-8"
    }

    tasks.withType<Jar>().configureEach {
        manifest {
            attributes["Implementation-Title"] = project.name
            attributes["Implementation-Version"] = project.version
        }
    }

    dependencies {
        testImplementation(platform("org.junit:junit-bom:5.11.4"))
        testImplementation("org.junit.jupiter:junit-jupiter")
        testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        // Mockito's current Byte Buddy release needs this opt-in while running
        // against the Java 25 toolchain required by Minecraft 26.2.
        jvmArgs("-Dnet.bytebuddy.experimental=true")
    }
}
