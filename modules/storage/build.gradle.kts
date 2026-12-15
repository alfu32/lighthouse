plugins { id("lighthouse.kotlin-library") }
dependencies { api(projects.coreModel); api(projects.coreVars); api(projects.coreTls)
    testImplementation(libs.okhttp.tls)
}
