plugins { id("lighthouse.kotlin-library") }
dependencies {
    api(projects.coreModel)
    implementation(libs.jmustache)
    // SQL snippets split statements and read JDBC URLs with the tokenizer and dialect table the app runs requests with
    implementation(projects.protoSql)
}
tasks.withType<Test> {
    // Optional external-tool verification of generated code (python/node/go/php/ruby/kotlinc...): -Plh.codegen.verify=true
    systemProperty("lh.codegen.verify", providers.gradleProperty("lh.codegen.verify").orElse("false").get())
    systemProperty("lh.codegen.update", providers.gradleProperty("lh.codegen.update").orElse("false").get())
    systemProperty("lh.codegen.goldenDir", layout.projectDirectory.dir("src/test/resources/golden").asFile.absolutePath)
}
