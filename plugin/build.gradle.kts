dependencies {
    implementation(project(":engine"))
    implementation(project(":api"))

    val modules = listOf("action", "advancement", "command", "config", "database", "dialog",
        "gui", "item", "packet", "runtime", "text", "trigger")
    for (module in modules) {
        compileOnly("com.aether:aether-$module:1.0.0")
        testImplementation("com.aether:aether-$module:1.0.0")
    }
    compileOnly("com.aether:aether-economy:1.0.0")
    testImplementation("com.aether:aether-economy:1.0.0")

    compileOnly(libs.paper.api)
    compileOnly(libs.sparrow.ui)
    compileOnly(libs.jetbrains.annotations)
    compileOnly(libs.gson)

    testImplementation(libs.paper.api)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.gson)
    testRuntimeOnly(libs.sqlite.jdbc)
    testRuntimeOnly(libs.caffeine)
    testRuntimeOnly(libs.sparrow.ui)
    testRuntimeOnly(libs.packetevents.spigot)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

extra["aetherPluginName"] = "AetherQuests"
extra["aetherPluginProjects"] = listOf(":api", ":engine")
apply(from = "../../AetherLib/gradle/aether-plugin-convention.gradle")
