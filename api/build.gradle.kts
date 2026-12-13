plugins { `maven-publish` }

dependencies {
    compileOnlyApi("com.aether:aether-action:1.0.0")
    compileOnlyApi("com.aether:aether-advancement:1.0.0")
    compileOnlyApi("com.aether:aether-trigger:1.0.0")
    compileOnlyApi("com.aether:aether-text:1.0.0")
    compileOnlyApi(libs.paper.api)
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") { from(components["java"]) }
    }
}
