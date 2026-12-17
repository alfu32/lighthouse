plugins { id("lighthouse.kotlin-library") }

dependencies {
    api(projects.coreModel)
    implementation(projects.httpEngine) // proxy adapter (lh.http.applyResolver)
    api(projects.coreVars)
    // Trust policy shared by every engine (trust everything / store + listed certificates).
    api(projects.coreTls)
    api(libs.okhttp)
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)

    testImplementation(libs.okhttp.mockwebserver3)
    testImplementation(libs.okhttp.tls)
}

// The hand-written Socket.IO server is shared with modules/e2e (which adds the same directory to its test sources); it never ships.
sourceSets["test"].kotlin.srcDir("src/testFixtures/kotlin")
