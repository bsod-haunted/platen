plugins {
    id("platen.kotlin.jvm")
    application
}


kotlin {
    // Test tooling, not a published API.
    explicitApi = org.jetbrains.kotlin.gradle.dsl.ExplicitApiMode.Disabled
}

application {
    mainClass.set("io.github.zsozso01.platen.testing.urforacle.UrfOracleGenKt")
}

dependencies {
    api(projects.protocol.raster)
}