plugins { id("lighthouse.kotlin-library") }

dependencies {
    api(projects.coreModel); api(projects.coreTls)
    api(projects.coreVars)
    implementation(projects.coreAuth)
    api(libs.okhttp)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.brotli.dec)

    testImplementation(libs.okhttp.mockwebserver3)
    testImplementation(libs.okhttp.tls)
}
kotlin.sourceSets["test"].kotlin.srcDir("../core-model/src/testFixtures/kotlin") // fake proxies
