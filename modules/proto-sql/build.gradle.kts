plugins { id("lighthouse.kotlin-library") }
dependencies {
    api(projects.coreModel)
    implementation(projects.httpEngine) // proxy adapter (lh.http.applyResolver)
    api(projects.coreVars)
    api(libs.kotlinx.coroutines.core)
    // Driver downloads use the app's TLS trust (core-tls) over OkHttp, like every other in-app HTTP call.
    implementation(projects.coreTls)
    api(libs.okhttp)
    // Bundled drivers: permissive licences only. They are found through java.sql.Driver ServiceLoader registrations (merged in the fat JAR).
    // MariaDB Connector/J (LGPL-2.1), MySQL Connector/J (GPL), Oracle, DB2 and others are NOT bundled: users add their JARs (docs/sql.md).
    runtimeOnly(libs.jdbc.postgresql)
    runtimeOnly(libs.jdbc.sqlite)
    runtimeOnly(libs.jdbc.h2)
    runtimeOnly(libs.jdbc.mssql)
}
kotlin.sourceSets["test"].kotlin.srcDir("../core-model/src/testFixtures/kotlin") // fake proxies
