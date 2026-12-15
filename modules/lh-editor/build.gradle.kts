plugins { id("lighthouse.kotlin-library") }
dependencies { implementation("com.formdev:flatlaf:3.7.2") }

tasks.test {
    systemProperty("java.awt.headless", "true")
    maxHeapSize = "3g"
}

// Manual large-document check (needs a display; run under xvfb):
//   xvfb-run -a ./gradlew :lh-editor:largeDocCheck -PlargeDocMb=20
tasks.register<JavaExec>("largeDocCheck") {
    group = "verification"
    description = "Opens a generated large JSON in a real frame and measures paint/scroll/edit timings."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("lh.editor.LargeDocumentCheckKt")
    maxHeapSize = "3g"
    args(providers.gradleProperty("largeDocMb").orElse("20").get())
    providers.gradleProperty("largeDocOut").orNull?.let { systemProperty("lh.check.out", it) }
}
