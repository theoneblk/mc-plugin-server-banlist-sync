plugins {
    id("com.gradleup.shadow")
    `maven-publish`
    id("com.modrinth.minotaur") version "2.10.0"
}

val paperApiVersion = providers.gradleProperty("paperApiVersion")
    .orElse("26.1.+")
    .get()

val paperApiTarget = providers.gradleProperty("paperApiTarget")
    .orElse("26.1")
    .get()

// Simulated server for PluginOnServerTest. Each build works with one Paper version only; a target
// without one still compiles that test, but does not run it.
val mockBukkitBuilds = mapOf(
    "26.1" to "mockbukkit-v26.1.2:4.115.0",
    "26.2" to "mockbukkit-v26.2:4.117.0",
    "26.3" to "mockbukkit-v26.3:4.134.1"
)
val mockBukkit = mockBukkitBuilds[paperApiTarget]

// Holds this plugin's own published jars. Public, so reading needs no token.
val forgejoPackages = "https://git.do.whydidibuildthis.xyz/api/packages/blake/maven"

repositories {
    exclusiveContent {
        forRepository { maven(forgejoPackages) }
        filter { includeGroup("dev.example.sync") }
    }
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:$paperApiVersion")
    implementation(project(":sync-core"))

    testImplementation("io.papermc.paper:paper-api:$paperApiVersion")
    testImplementation("com.h2database:h2:2.6.260")
    // The other drivers are not used, but the store providers link against them.
    testImplementation("org.mongodb:mongodb-driver-sync:5.13.0")
    testImplementation("org.mariadb.jdbc:mariadb-java-client:3.5.3")
    testImplementation("org.postgresql:postgresql:42.7.7")
    testImplementation("org.mockbukkit.mockbukkit:${mockBukkit ?: mockBukkitBuilds.getValue("26.1")}")
    testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.processResources {
    inputs.property("version", project.version)
    inputs.property("apiVersion", paperApiTarget)
    filesMatching("plugin.yml") {
        expand(
            "version" to project.version,
            "apiVersion" to paperApiTarget
        )
    }
}

tasks.test {
    if (mockBukkit == null) {
        exclude("**/PluginOnServerTest*")
        doFirst { logger.warn("No MockBukkit build for Paper $paperApiTarget: PluginOnServerTest is not run.") }
    }
    // MockBukkit skips a test that reaches something it does not simulate, which would look like a pass.
    addTestListener(object : TestListener {
        override fun beforeSuite(suite: TestDescriptor) = Unit
        override fun beforeTest(test: TestDescriptor) = Unit
        override fun afterTest(test: TestDescriptor, result: TestResult) = Unit
        override fun afterSuite(suite: TestDescriptor, result: TestResult) {
            if (suite.parent == null && result.skippedTestCount > 0) {
                throw GradleException("${result.skippedTestCount} test(s) were skipped; see the test report")
            }
        }
    })
}

tasks.jar {
    archiveClassifier.set("plain")
}

tasks.shadowJar {
    archiveBaseName.set("BanSync")
    archiveVersion.set(project.version.toString())
    archiveClassifier.set(paperApiTarget)
}

tasks.build {
    dependsOn(tasks.shadowJar)
}

// One for each Paper version, such as 1.0.0-26.4 or 1.0.0-26.4-SNAPSHOT. Maven only treats a version
// as a snapshot when -SNAPSHOT comes last.
val pluginVersion = project.version.toString()
val publishedVersion = pluginVersion.removeSuffix("-SNAPSHOT") + "-$paperApiTarget" +
    if (pluginVersion.endsWith("-SNAPSHOT")) "-SNAPSHOT" else ""

publishing {
    publications {
        create<MavenPublication>("maven") {
            // The jar to install on a server. It is complete, so the package lists no dependencies.
            artifact(tasks.shadowJar) { classifier = null } // the version already names the Paper version
            version = publishedVersion
        }
    }
    repositories {
        maven(forgejoPackages) {
            name = "Forgejo"
            credentials(HttpHeaderCredentials::class) {
                name = "Authorization"
                value = "token ${providers.environmentVariable("PACKAGES_TOKEN").orNull}"
            }
            authentication { create<HttpHeaderAuthentication>("header") }
        }
    }
}

// Forgejo refuses to replace a release, so only the build of a tag may publish one. Without this, a
// master build of a commit that is already tagged would race the build of the tag.
val mayPublish = publishedVersion.endsWith("-SNAPSHOT") ||
    providers.environmentVariable("FORGEJO_REF_TYPE").orNull == "tag"
tasks.withType<PublishToMavenRepository>().configureEach {
    onlyIf("the version is a snapshot or this is the build of a tag") { mayPublish }
}

// The jar that CI already published to Forgejo, so that Modrinth gets the same file. Detached, because
// a configuration of this project would resolve these coordinates to the project itself.
val publishedJar = configurations.detachedConfiguration(
    dependencies.create("$group:$name:$publishedVersion@jar")
)

// Run by the CI build of a tag, which also sets MODRINTH_TOKEN.
modrinth {
    projectId.set(providers.environmentVariable("MODRINTH_PROJECT_ID"))
    versionNumber.set(publishedVersion)
    versionType.set("release")
    changelog.set("")
    uploadFile.set(provider { publishedJar.singleFile })
    autoAddDependsOn.set(false) // it would download the jar in every build
    // Every Minecraft version this jar supports, separated by commas.
    gameVersions.set(
        providers.gradleProperty("modrinthGameVersions").orElse(paperApiTarget).map { it.split(",") }
    )
    loaders.set(listOf("paper"))
}

tasks.modrinth {
    setDependsOn(emptyList<Any>()) // Minotaur adds assemble, but nothing needs to be built
}
