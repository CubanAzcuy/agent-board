plugins {
    alias(libs.plugins.jvm)
    alias(libs.plugins.serialization)
    application
}

application {
    mainClass = "board.ServerKt"
    // The board holds under a megabyte of data. Without a limit Java takes memory by the size of the computer and keeps it.
    applicationDefaultJvmArgs = listOf("-Xms16m", "-Xmx160m", "-XX:+UseSerialGC", "-Xss512k", "-XX:MaxMetaspaceSize=96m", "-XX:ReservedCodeCacheSize=48m")
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.negotiation)
    implementation(libs.ktor.server.status)
    implementation(libs.ktor.server.compression)
    implementation(libs.ktor.json)
    implementation(libs.logback)
    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test)
}

// The server hosts the website, so the wasm build is packed into its jar.
tasks.processResources {
    dependsOn(":app:wasmJsBrowserDistribution")
    from(project(":app").layout.buildDirectory.dir("dist/wasmJs/productionExecutable")) { into("web") }
}
