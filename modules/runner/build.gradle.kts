plugins { id("lighthouse.kotlin-library") }
dependencies {
    api(projects.coreModel)
    api(projects.coreVars)
    api(projects.storage)
    api(projects.httpEngine)
    api(projects.coreAuth)
    api(projects.reporters)
    api(projects.scriptQuickjs)
    implementation(projects.protoMcp)
    implementation(projects.protoSql)   // result document for scripts and assertions; the engine itself is found through ServiceLoader
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(projects.mockIdp)
    testImplementation(libs.okhttp.tls)
}
tasks.withType<Test> { jvmArgs("--enable-native-access=ALL-UNNAMED") }
