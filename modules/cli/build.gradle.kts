plugins { id("lighthouse.kotlin-library"); application }
dependencies {
    implementation(projects.runner)
    implementation(projects.importers)
    implementation(projects.mockEngine)
    implementation(projects.mockIdp)
    implementation(projects.codegen)
    implementation(projects.coreAuth)
    implementation(projects.storage)
    implementation(projects.coreVars)
    implementation(projects.coreModel)
    implementation(projects.coreNet)
    implementation(projects.secretsKeepass)
    implementation(projects.nativeBridge)
    // Protocol engines are discovered through ServiceLoader (lh.exec.ProtocolEngine); the runner only sees the interface.
    runtimeOnly(projects.protoGraphql)
    runtimeOnly(projects.protoGrpc)
    runtimeOnly(projects.protoWs)
    runtimeOnly(projects.protoSse)
    runtimeOnly(projects.protoNet)
    implementation(projects.netSession)   // session engine + the well-known protocol library (`lh net ...`)
    runtimeOnly(projects.protoSocketio)
    runtimeOnly(projects.protoSoap)
    runtimeOnly(projects.protoMqtt)
    runtimeOnly(projects.protoMcp)
    runtimeOnly(projects.protoAi)
    implementation(projects.protoSql)     // JDBC drivers (bundled + --driver / LH_JDBC_DRIVERS), `lh sql ...`; no AWT anywhere in it
    implementation(libs.clikt)
    implementation(libs.kotlinx.serialization.json)
}
application {
    mainClass.set("lh.cli.MainKt")
    // FFM (QuickJS binding) needs native access; the fat JAR carries the same via the manifest attribute.
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
    applicationName = "lh"
}
// `lh version` reads Implementation-Version; the release workflow passes -Plh.version=<tag without the leading v>.
val lhVersion = providers.gradleProperty("lh.version").orElse("0.1.0-dev")
tasks.jar { manifest { attributes("Main-Class" to "lh.cli.MainKt", "Enable-Native-Access" to "ALL-UNNAMED", "Implementation-Version" to lhVersion.get()) } }
tasks.withType<Test> {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Tests never read or write the real ~/.lighthouse (downloaded drivers, TLS settings): an empty per-build home.
    systemProperty("lh.home", layout.buildDirectory.dir("test-home").get().asFile.absolutePath)
}

// docs/cli.md is generated from the command definitions; CliDocsTest fails when the committed file is stale.
val cliDocFile = rootProject.layout.projectDirectory.file("docs/cli.md")
tasks.register<JavaExec>("generateCliDocs") {
    group = "documentation"
    description = "Regenerates docs/cli.md from the lh command tree"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("lh.cli.CliDocs")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args(cliDocFile.asFile.absolutePath)
}
tasks.test {
    inputs.file(cliDocFile).optional()
    systemProperty("lh.docs.cli", cliDocFile.asFile.absolutePath)
}
