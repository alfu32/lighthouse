plugins { id("lighthouse.kotlin-library") }
dependencies {
    api(projects.coreModel)
    api(projects.coreVars)
    api(projects.storage)
    api(projects.httpEngine)
    api(projects.coreAuth)
    api(projects.reporters)
    api(projects.scriptQuickjs)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
}
tasks.withType<Test> { jvmArgs("--enable-native-access=ALL-UNNAMED") }
