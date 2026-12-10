import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// What must match the Python reference byte for byte: keys, transactions, message encryption,
// and the node API. Plain JVM, so it is tested without a device.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")
    // Android has org.json built in; the app excludes this copy.
    implementation("org.json:json:20240303")
    testImplementation(kotlin("test"))
}

// The messaging kits are apps/messaging/*.sql: one copy, packaged as resources.
tasks.processResources {
    from(rootProject.file("../apps/messaging")) {
        include("inbox.sql", "posts.sql", "rooms.sql", "profile.sql", "data.sql")
        into("org/sqlchain/core")
    }
}

tasks.test {
    useJUnit()
    systemProperty("sqlchain.vectors", rootProject.file("../tests/vectors").absolutePath)
    // Set SQLCHAIN_API (e.g. http://127.0.0.1:8401) to also run LiveNodeTest against a local network.
    System.getenv("SQLCHAIN_API")?.let { environment("SQLCHAIN_API", it) }
    testLogging { events("passed", "skipped", "failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
