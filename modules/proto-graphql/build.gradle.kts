plugins { id("lighthouse.kotlin-library") }

dependencies {
    api(projects.coreModel)
    api(projects.coreVars)
    api(projects.httpEngine)
    api(libs.okhttp)
    api(libs.kotlinx.coroutines.core)
    api(libs.graphql.java)

    testImplementation(libs.okhttp.mockwebserver3)
    testImplementation(libs.okhttp.tls)
}
