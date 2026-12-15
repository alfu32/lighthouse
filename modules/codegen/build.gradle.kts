plugins { id("lighthouse.kotlin-library") }
dependencies {
    api(projects.coreModel)
    implementation(libs.jmustache)
}
tasks.withType<Test> {
    // Optional external-tool verification of generated code (python/node/go/php/ruby/kotlinc...): -Plh.codegen.verify=true
    systemProperty("lh.codegen.verify", providers.gradleProperty("lh.codegen.verify").orElse("false").get())
    systemProperty("lh.codegen.update", providers.gradleProperty("lh.codegen.update").orElse("false").get())
    systemProperty("lh.codegen.goldenDir", layout.projectDirectory.dir("src/test/resources/golden").asFile.absolutePath)
}
