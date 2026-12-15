plugins { id("lighthouse.kotlin-library") }
dependencies {
    api(projects.coreModel)
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.okhttp.tls)
}
