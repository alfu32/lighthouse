plugins { id("lighthouse.kotlin-library") }
dependencies {
    api(projects.coreModel)
    api(projects.storage)
    api(libs.jgit)
    implementation(libs.jgit.ssh.apache)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.kotlinx.coroutines.core)
}
