plugins { id("lighthouse.kotlin-library") }
dependencies { implementation(libs.kotlinx.serialization.json) }
tasks.withType<Test> { jvmArgs("--enable-native-access=ALL-UNNAMED") }
