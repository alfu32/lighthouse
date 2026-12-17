plugins { id("lighthouse.kotlin-library") }

// Proxy configuration that needs more than java.net: persisted settings (+ secret store), PAC evaluation (QuickJS sandbox), installation.
dependencies {
    api(projects.coreModel)
    api(projects.coreVars)
    implementation(projects.coreTls)
    api(projects.scriptQuickjs)
    api(libs.kotlinx.coroutines.core)
}
kotlin.sourceSets["test"].kotlin.srcDir("../core-model/src/testFixtures/kotlin")
tasks.withType<Test> { jvmArgs("--enable-native-access=ALL-UNNAMED") }
