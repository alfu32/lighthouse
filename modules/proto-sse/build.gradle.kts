plugins { id("lighthouse.kotlin-library") }
dependencies { api(projects.coreModel); api(projects.coreVars); api(projects.coreTls); api(projects.httpEngine); api(libs.okhttp); api(libs.kotlinx.coroutines.core)
    testImplementation(libs.okhttp.mockwebserver3); testImplementation(libs.okhttp.tls)
}
