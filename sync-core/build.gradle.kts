plugins {
    `java-library`
}

dependencies {
    // Every supported database driver. The plugin declares these as Paper
    // libraries (plugin.yml) so the server supplies them at runtime; here
    // they're compileOnly so the jars we build never bundle them.
    compileOnly("com.h2database:h2:2.6.260")
    compileOnly("org.mongodb:mongodb-driver-sync:5.13.0")
    compileOnly("org.mariadb.jdbc:mariadb-java-client:3.5.3")
    compileOnly("org.postgresql:postgresql:42.7.7")

    // Our own tests still need real drivers on the runtime classpath.
    testImplementation("com.h2database:h2:2.6.260")
    testImplementation("org.mongodb:mongodb-driver-sync:5.13.0")
    testImplementation("org.mariadb.jdbc:mariadb-java-client:3.5.3")
    testImplementation("org.postgresql:postgresql:42.7.7")

    testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
