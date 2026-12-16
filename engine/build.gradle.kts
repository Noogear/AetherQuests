dependencies {
    api(project(":api"))
    for (module in listOf("action", "advancement", "database", "item", "objective", "packet", "runtime", "text", "trigger")) {
        compileOnly("com.aether:aether-$module:${libs.versions.aetherLib.get()}")
        testImplementation("com.aether:aether-$module:${libs.versions.aetherLib.get()}")
    }
    annotationProcessor(libs.aether.database.apt)
    compileOnly("com.aether:aether-economy:${libs.versions.aetherLib.get()}")
    testImplementation("com.aether:aether-economy:${libs.versions.aetherLib.get()}")
    compileOnly(libs.paper.api)
    compileOnly(libs.caffeine)
    compileOnly(libs.gson)
    testImplementation(libs.paper.api)
    testImplementation(libs.caffeine)
    testImplementation(libs.gson)
    testRuntimeOnly(libs.sqlite.jdbc)
    testRuntimeOnly(libs.packetevents.spigot)
}
