plugins {
    id("com.aether.library")
}

dependencies {
    compileOnlyApi(libs.aether.action)
    compileOnlyApi(libs.aether.objective)
    compileOnlyApi(libs.aether.advancement)
    compileOnlyApi(libs.aether.runtime)
    compileOnlyApi(libs.aether.trigger)
    compileOnlyApi(libs.aether.text)
    compileOnlyApi(libs.paper.api)
}
