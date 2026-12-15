plugins { id("lighthouse.kotlin-library") }

dependencies {
    api(projects.coreModel)
    api(projects.scriptQuickjs)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
}

// script-quickjs binds libqjs through the FFM API (JDK 25).
tasks.withType<Test> { jvmArgs("--enable-native-access=ALL-UNNAMED") }
