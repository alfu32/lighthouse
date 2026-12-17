plugins { id("lighthouse.kotlin-library") }
dependencies {
    api(projects.coreModel)
    api(projects.coreVars)
    api(projects.coreTls)
    api(libs.kotlinx.coroutines.core)
    api(libs.grpc.okhttp)
    api(libs.grpc.protobuf)
    api(libs.grpc.stub)
    api(libs.grpc.services)
    api(libs.protobuf.java)
    api(libs.protobuf.java.util)
    // Wire's schema module drags in code generators we never use (kotlinpoet/javapoet/kotlin-reflect, ~6 MB); only
    // the .proto parser/linker is needed here.
    implementation(libs.wire.schema) {
        exclude(group = "com.squareup", module = "kotlinpoet")
        exclude(group = "com.squareup", module = "kotlinpoet-jvm")
        exclude(group = "com.palantir.javapoet", module = "javapoet")
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-reflect")
    }
    testImplementation(libs.grpc.inprocess)
    testImplementation(libs.grpc.netty.shaded)
    testImplementation(libs.okhttp.tls)
}
kotlin.sourceSets["test"].kotlin.srcDir("../core-model/src/testFixtures/kotlin") // fake proxies
