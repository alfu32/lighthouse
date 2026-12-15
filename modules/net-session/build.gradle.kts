plugins { id("lighthouse.kotlin-library") }

// Negotiation sessions (FR-NEG): a declarative state machine over proto-net's Connection/Framer pieces, plus the
// well-known protocol library (FR-STD) as bundled session definitions under resources/protocols.
dependencies {
    api(projects.coreModel)
    api(projects.protoNet)
    implementation(projects.coreVars)
    implementation(projects.coreTls)      // structured TLS trust failures (TlsErrors)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.okhttp.tls)
}
