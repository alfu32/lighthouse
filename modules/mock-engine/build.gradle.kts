plugins { id("lighthouse.kotlin-library") }

dependencies {
    api(projects.coreModel)
    api(projects.scriptQuickjs)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(projects.netSession)   // server-role negotiation sessions as mocks (SessionMockServer)
    implementation(projects.storage)      // saved examples of a collection (ExampleCollections)
    implementation(projects.importers)    // examples documented by OpenAPI / Postman / Insomnia files (ExampleCollections)
}

// script-quickjs binds libqjs through the FFM API (JDK 25).
tasks.withType<Test> { jvmArgs("--enable-native-access=ALL-UNNAMED") }
