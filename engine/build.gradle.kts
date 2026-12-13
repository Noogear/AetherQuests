dependencies {
    api(project(":api"))
    for (module in listOf("action", "advancement", "database", "item", "runtime", "text", "trigger")) {
        compileOnly("com.aether:aether-$module:1.0.0")
        testImplementation("com.aether:aether-$module:1.0.0")
    }
    compileOnly("com.aether:aether-economy:1.0.0")
    testImplementation("com.aether:aether-economy:1.0.0")
    compileOnly(libs.paper.api)
    compileOnly(libs.caffeine)
    compileOnly(libs.gson)
    testImplementation(libs.paper.api)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.gson)
    testRuntimeOnly(libs.sqlite.jdbc)
    testRuntimeOnly(libs.caffeine)
    testRuntimeOnly(libs.packetevents.spigot)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
