plugins { id("lighthouse.kotlin-library"); application }

dependencies {
    implementation(projects.coreModel)
    implementation(projects.coreVars)
    implementation(projects.storage)
    implementation(projects.httpEngine)
    implementation(projects.lhEditor)
    implementation(projects.importers)
    implementation(projects.secretsKeepass)
    implementation(projects.runner)
    implementation(projects.reporters)
    implementation(projects.mockEngine)
    implementation(projects.coreAuth)
    implementation(projects.scriptQuickjs)
    implementation(projects.git)
    implementation(libs.kotlinx.coroutines.core)
    implementation("com.formdev:flatlaf:3.7.2")
}

// Shown in the window title and About box; the release workflow passes -Plh.version=<tag without the leading v>.
val lhVersion = providers.gradleProperty("lh.version").orElse("0.1.0-dev")
tasks.jar { manifest { attributes("Implementation-Version" to lhVersion.get()) } }

application {
    mainClass.set("lh.app.MainKt")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

val testRuntime = the<SourceSetContainer>()["test"].runtimeClasspath

// Renders the app against a local echo server and writes a PNG. Run under a virtual display:
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:screenshot -Pshot.theme=dark
tasks.register<JavaExec>("screenshot") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.ScreenshotDemoKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val out = providers.gradleProperty("shot.out").orElse(layout.projectDirectory.file("docs/screenshot.png").asFile.absolutePath)
    val theme = providers.gradleProperty("shot.theme").orElse("light")
    val view = providers.gradleProperty("shot.view").orElse("requests")
    args(out.get(), theme.get(), view.get())
}

// Swing smoke tests. They open real windows, so they only run when asked (use xvfb-run on servers).
tasks.register<Test>("guiTest") {
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    systemProperty("lh.gui.test", "true")
    filter { includeTestsMatching("lh.app.MainFrameSmokeTest"); includeTestsMatching("lh.app.SettingsGuiTest") }
    useJUnitPlatform()
}

tasks.withType<Test> { jvmArgs("--enable-native-access=ALL-UNNAMED") }

// Renders the folder settings tab, the request editor's inherited view and the raw-text variable/header editors.
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:settingsShots
tasks.register<JavaExec>("settingsShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.SettingsScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val dir = layout.projectDirectory.dir("docs").asFile.absolutePath
    val theme = providers.gradleProperty("shot.theme").orElse("light")
    args("$dir/settings-tab.png", "$dir/inherited.png", "$dir/text-vars-yaml.png", "$dir/text-headers.png", theme.get())
}
