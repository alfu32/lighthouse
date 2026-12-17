plugins { id("lighthouse.kotlin-library") }

// End-to-end tests: collection files on disk -> the real `lh` CLI entry -> protocol engines (via ServiceLoader on the
// CLI's runtime classpath, exactly as in the packaged distribution) -> real in-process servers on 127.0.0.1.
// Nothing here ships; the module has no main sources.
dependencies {
    testImplementation(projects.cli)
    testImplementation(projects.runner)
    testImplementation(projects.storage)
    testImplementation(projects.mockIdp)
    testImplementation(projects.coreAuth)
    testImplementation(projects.coreModel)
    testImplementation(projects.reporters)
    testImplementation(projects.protoGrpc)      // GrpcSchemaService builds the descriptors the test gRPC server serves
    testImplementation(projects.protoNet)       // framers/checksums for the raw TCP echo server
    testImplementation(projects.protoMqtt)      // packet codec for the fake MQTT broker
    testImplementation(projects.netSession)     // the protocol library size the `lh net protocols` test expects
    testImplementation(projects.protoSocketio)  // packet codec for the fake Socket.IO server
    testImplementation(libs.kotlinx.serialization.json)
    testImplementation(libs.okhttp.mockwebserver3)
    testImplementation(libs.okhttp.tls)
    testImplementation(libs.grpc.netty.shaded)
    testImplementation(libs.grpc.protobuf)
    testImplementation(libs.grpc.stub)
    testImplementation(libs.grpc.services)
    testImplementation(libs.protobuf.java)
}

tasks.withType<Test> {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // The subprocess test runs the installed distribution; make sure it is built first.
    dependsOn(":cli:installDist")
    systemProperty("lh.cli.installDir", project(":cli").layout.buildDirectory.dir("install/lh").get().asFile.absolutePath)
}

// Fake MCP server and fake LLM providers, shared with the proto-mcp / proto-ai unit tests.
kotlin.sourceSets["test"].kotlin.srcDir("../proto-mcp/src/testFixtures/kotlin")
kotlin.sourceSets["test"].kotlin.srcDir("../proto-ai/src/testFixtures/kotlin")
// Fake MQTT broker and fake Socket.IO server, shared with the proto-mqtt / proto-socketio unit tests.
kotlin.sourceSets["test"].kotlin.srcDir("../proto-mqtt/src/testFixtures/kotlin")
kotlin.sourceSets["test"].kotlin.srcDir("../proto-socketio/src/testFixtures/kotlin")
kotlin.sourceSets["test"].kotlin.srcDir("../core-model/src/testFixtures/kotlin") // fake HTTP/SOCKS proxies
