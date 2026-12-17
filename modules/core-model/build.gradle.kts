plugins { id("lighthouse.kotlin-library") }
dependencies { api(libs.kotlinx.serialization.json); api(libs.kaml); api(libs.kotlinx.coroutines.core) }

kotlin.sourceSets["test"].kotlin.srcDir("src/testFixtures/kotlin")
