plugins { id("lighthouse.kotlin-library"); application }
dependencies {
    implementation(projects.runner)
    implementation(projects.importers)
    implementation(projects.mockEngine)
    implementation(projects.secretsKeepass)
    implementation(projects.nativeBridge)
    // Protocol engines are discovered through ServiceLoader (lh.exec.ProtocolEngine); the runner only sees the interface.
    runtimeOnly(projects.protoGraphql)
    runtimeOnly(projects.protoGrpc)
    runtimeOnly(projects.protoWs)
    runtimeOnly(projects.protoSse)
    runtimeOnly(projects.protoNet)
    implementation(libs.clikt)
    implementation(libs.kotlinx.serialization.json)
}
application {
    mainClass.set("lh.cli.MainKt")
    // FFM (QuickJS binding) needs native access; the fat JAR carries the same via the manifest attribute.
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
    applicationName = "lh"
}
tasks.jar { manifest { attributes("Main-Class" to "lh.cli.MainKt", "Enable-Native-Access" to "ALL-UNNAMED") } }
tasks.withType<Test> { jvmArgs("--enable-native-access=ALL-UNNAMED") }
