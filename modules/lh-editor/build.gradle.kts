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

// docs/editor-keys.md is generated from the editor keymap; EditorKeymapDocsTest fails when the committed file is stale.
val editorKeysDoc = rootProject.layout.projectDirectory.file("docs/editor-keys.md")
tasks.register<JavaExec>("generateEditorKeysDocs") {
    group = "documentation"
    description = "Regenerates docs/editor-keys.md from the editor keymap"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("lh.editor.EditorKeymap")
    args(editorKeysDoc.asFile.absolutePath)
}
tasks.test {
    inputs.file(editorKeysDoc).optional()
    systemProperty("lh.docs.editorKeys", editorKeysDoc.asFile.absolutePath)
}
