plugins { id("lighthouse.kotlin-library") }
dependencies {
    api(projects.coreModel)
    api(libs.nimbus.jose.jwt)
}
