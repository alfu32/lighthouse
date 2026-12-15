plugins { id("lighthouse.kotlin-library") }

dependencies {
    api(projects.coreModel)
    api(projects.coreVars)
    // Only the public config types (TlsOptions, ProxyOptions, ClientCertificate) are reused; its client factory is internal.
    api(projects.httpEngine)
    api(libs.okhttp)
    api(libs.kotlinx.coroutines.core)

    testImplementation(libs.okhttp.mockwebserver3)
    testImplementation(libs.okhttp.tls)
}
