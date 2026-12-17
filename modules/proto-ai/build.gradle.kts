plugins { id("lighthouse.kotlin-library") }

dependencies {
    api(projects.coreModel)
    implementation(projects.httpEngine) // proxy adapter (lh.http.applyResolver)
    api(projects.coreTls)
    api(projects.protoSse)          // SseParser
    api(libs.okhttp)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.okhttp.mockwebserver3)
}

// The fake provider server is shared with the end-to-end tests (modules/e2e adds the same directory).
kotlin.sourceSets["test"].kotlin.srcDir("src/testFixtures/kotlin")
