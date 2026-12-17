plugins { id("lighthouse.kotlin-library") }

dependencies {
    api(projects.coreModel)
    implementation(projects.httpEngine) // proxy adapter for the ws:// transport
    api(projects.coreVars)
    // Trust policy shared by every engine (trust everything / store + listed certificates).
    api(projects.coreTls)
    // Only the ws:// and wss:// transports use OkHttp; mqtt:// and mqtts:// are plain JDK sockets.
    api(libs.okhttp)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.okhttp.mockwebserver3)
    testImplementation(libs.okhttp.tls)
}

// The hand-written broker is shared with modules/e2e (which adds the same directory to its test sources); it never ships.
sourceSets["test"].kotlin.srcDir("src/testFixtures/kotlin")
