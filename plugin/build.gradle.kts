plugins {
    id("com.aether.plugin")
}

dependencies {
    compileOnly(libs.aether.kernel)
    testImplementation(libs.aether.kernel)
    implementation(project(":engine"))
    implementation(project(":api"))

    for (module in listOf(
        libs.aether.action, libs.aether.advancement, libs.aether.command, libs.aether.config,
        libs.aether.database, libs.aether.dialog, libs.aether.gui, libs.aether.item,
        libs.aether.objective, libs.aether.packet, libs.aether.runtime, libs.aether.text, libs.aether.trigger,
        libs.aether.economy
    )) {
        compileOnly(module)
        testImplementation(module)
    }

    compileOnly(libs.paper.api)
    compileOnly(libs.sparrow.ui)
    compileOnly(libs.jetbrains.annotations)
    compileOnly(libs.gson)

    testImplementation(libs.paper.api)
    testImplementation(libs.gson)
    testRuntimeOnly(libs.sqlite.jdbc)
    testRuntimeOnly(libs.caffeine)
    testRuntimeOnly(libs.sparrow.ui)
    testRuntimeOnly(libs.packetevents.spigot)
}

aetherPlugin {
    pluginName.set("AetherQuests")
    bundleProjects.set(listOf(":api", ":engine"))
}
