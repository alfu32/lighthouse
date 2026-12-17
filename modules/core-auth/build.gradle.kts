plugins { id("lighthouse.kotlin-library") }
dependencies {
    api(projects.coreModel)
    api(projects.coreTls)
    api(libs.nimbus.jose.jwt)
    testImplementation(libs.okhttp.tls)
}
kotlin.sourceSets["test"].kotlin.srcDir("../core-model/src/testFixtures/kotlin") // fake proxies
