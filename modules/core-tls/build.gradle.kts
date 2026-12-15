plugins { id("lighthouse.kotlin-library") }
dependencies {
    api(projects.coreModel)
    // Only for the OkHttpTls convenience; every OkHttp-based engine brings OkHttp itself.
    compileOnly(libs.okhttp)
    testImplementation(libs.okhttp)
    testImplementation(libs.okhttp.tls)
    testImplementation(libs.okhttp.mockwebserver3)
}
