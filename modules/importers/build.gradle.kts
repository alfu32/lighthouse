plugins { id("lighthouse.kotlin-library") }
dependencies { api(projects.coreModel) }

tasks.test {
    val conformance = rootProject.layout.projectDirectory.dir("conformance")
    inputs.dir(conformance)
    systemProperty("lh.conformance.dir", conformance.asFile.absolutePath)
    // UPDATE_GOLDEN=1 ./gradlew :importers:test regenerates conformance/**/expected.json
    inputs.property("updateGolden", providers.environmentVariable("UPDATE_GOLDEN").orElse(""))
    environment("UPDATE_GOLDEN", providers.environmentVariable("UPDATE_GOLDEN").orElse("").get())
}
