plugins { id("lighthouse.kotlin-library") }

dependencies {
    api(projects.coreModel)
    api(projects.coreVars)
    // SOAP is one HTTP POST: the HTTP engine supplies TLS, proxy, redirects, cookies and timings.
    api(projects.httpEngine)
    api(libs.kotlinx.coroutines.core)
}
