plugins { id("lighthouse.kotlin-library") }
dependencies {
    api(projects.coreModel)
    implementation("it.krzeminski:snakeyaml-engine-kmp:3.0.1") // YAML with quoting kept: "12345" stays a string (Apache-2.0, already a runtime dependency of kaml)
    implementation(projects.storage) // loaded collections for CollectionExport
    implementation(projects.protoSql) // the SQL tokenizer, for the .sql script export
    implementation(projects.protoSoap) // WSDL reader (XXE-safe) shared with the SOAP engine
}

tasks.test {
    val conformance = rootProject.layout.projectDirectory.dir("conformance")
    inputs.dir(conformance)
    systemProperty("lh.conformance.dir", conformance.asFile.absolutePath)
    // UPDATE_GOLDEN=1 ./gradlew :importers:test regenerates conformance/**/expected.json
    inputs.property("updateGolden", providers.environmentVariable("UPDATE_GOLDEN").orElse(""))
    environment("UPDATE_GOLDEN", providers.environmentVariable("UPDATE_GOLDEN").orElse("").get())
}
