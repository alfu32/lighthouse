plugins { id("lighthouse.kotlin-library") }
dependencies { api(projects.coreModel); api(projects.coreVars); api(libs.okhttp); api(libs.kotlinx.coroutines.core) }
