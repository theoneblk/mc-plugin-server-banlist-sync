plugins {
    id("pl.allegro.tech.build.axion-release") version "1.21.5"
    // Declared here so the plugin module can apply Shadow without a version.
    id("com.gradleup.shadow") version "9.0.0" apply false
}

scmVersion {
    tag {
        prefix.set("v")
        initialVersion({ _, _ -> "1.0.0" })
    }
    versionCreator("simple")
}

val pluginVersion = providers.gradleProperty("releaseVersion").orNull ?: scmVersion.version

allprojects {
    group = "dev.example.sync"
    version = pluginVersion

    repositories {
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
    }

    // `make build-all` runs one Gradle build per Paper target in parallel, so each target gets
    // its own build directory. Without the property, output stays in build/.
    providers.gradleProperty("paperApiTarget").orNull?.let { target ->
        layout.buildDirectory.set(layout.projectDirectory.dir("build/$target"))
    }
}

val javaVersion = providers.gradleProperty("javaVersion")
    .orElse("25")
    .get()
    .toInt()

subprojects {
    apply(plugin = "java")

    extensions.configure<JavaPluginExtension> {
        toolchain.languageVersion.set(JavaLanguageVersion.of(javaVersion))
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.release.set(javaVersion)
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
    }
}
