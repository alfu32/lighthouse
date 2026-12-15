plugins { id("lighthouse.kotlin-library") }
dependencies {
    api(projects.coreModel)
    api(projects.coreTls)
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.okhttp.tls)
}
