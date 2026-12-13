dependencies {
    api(project(":api"))
    for (module in listOf("action", "advancement", "database", "item", "runtime", "text", "trigger")) {
        compileOnly("com.aether:aether-$module:${libs.versions.aetherLib.get()}")
        testImplementation("com.aether:aether-$module:${libs.versions.aetherLib.get()}")
    }
    compileOnly("com.aether:aether-economy:${libs.versions.aetherLib.get()}")
    testImplementation("com.aether:aether-economy:${libs.versions.aetherLib.get()}")
    compileOnly(libs.paper.api)
    compileOnly(libs.caffeine)
    compileOnly(libs.gson)
    testImplementation(libs.paper.api)
    testImplementation(libs.gson)
    testRuntimeOnly(libs.sqlite.jdbc)
    testRuntimeOnly(libs.caffeine)
    testRuntimeOnly(libs.packetevents.spigot)
}
