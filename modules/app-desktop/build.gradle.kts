plugins { id("lighthouse.kotlin-library"); application }

dependencies {
    implementation(projects.coreModel)
    implementation(projects.coreNet)
    implementation(projects.coreVars)
    implementation(projects.storage)
    implementation(projects.coreTls)
    implementation(projects.httpEngine)
    implementation(projects.lhEditor)
    implementation(projects.importers)
    implementation(projects.secretsKeepass)
    implementation(projects.runner)
    implementation(projects.reporters)
    implementation(projects.mockEngine)
    implementation(projects.mockIdp)
    implementation(projects.codegen)
    implementation(projects.coreAuth)
    implementation(projects.scriptQuickjs)
    implementation(projects.git)
    // protocol editors (lh.app.proto) use the schema services and interactive sessions; the engines also load via ServiceLoader
    implementation(projects.protoGraphql)
    implementation(projects.protoGrpc)
    implementation(projects.protoWs)
    implementation(projects.protoSse)
    implementation(projects.protoNet)
    implementation(projects.netSession)     // negotiation designer (lh.app.session)
    implementation(projects.protoSocketio)
    implementation(projects.protoSoap)
    implementation(projects.protoMqtt)
    implementation(projects.protoSql)
    implementation(projects.protoMcp)
    implementation(projects.protoAi)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.jsvg)               // SVG response bodies, loaded with every external resource denied
    implementation("com.formdev:flatlaf:3.7.2")
    implementation("com.formdev:flatlaf-fonts-jetbrains-mono:2.304")   // JetBrains Mono, SIL OFL 1.1: the default code font
    testImplementation(libs.okhttp.mockwebserver3)
    testImplementation(libs.grpc.netty.shaded)
}

// ---- icons: SVG masters (docs/assets) -> PNG / ICO / ICNS, pure JVM (JSVG + Java2D), no external tools -------------------------
// `renderIcons` writes build/icons (png/<variant>/<size>.png, ico/, icns/): the distribution zips that. `generateIcons` copies the
// files that are COMMITTED (window icon PNGs, docs/assets/*.ico) from there. IconsUpToDateTest (part of `test`) fails when the
// committed files no longer match the masters, so a plain checkout builds without any generation step.
val icontools = sourceSets.create("icontools")
dependencies {
    "icontoolsImplementation"(libs.jsvg)
    testImplementation(icontools.output)
}
val iconAssets = rootProject.layout.projectDirectory.dir("docs/assets")
val iconResources = layout.projectDirectory.dir("src/main/resources/lh/app/icons")
val renderedIcons = layout.buildDirectory.dir("icons")
val renderIcons = tasks.register<JavaExec>("renderIcons") {
    group = "build"
    description = "Renders every SVG icon master to PNG, ICO and ICNS under build/icons"
    classpath = icontools.runtimeClasspath
    mainClass.set("lh.icons.IconToolsKt")
    jvmArgs("-Djava.awt.headless=true")
    inputs.files(fileTree(iconAssets) { include("*.svg") }).withPropertyName("masters").withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(renderedIcons)
    val outDir = renderedIcons.get().asFile
    args(iconAssets.asFile.absolutePath, outDir.absolutePath)
    doFirst { outDir.deleteRecursively() }
}
tasks.register<Copy>("generateIcons") {
    group = "build"
    description = "Regenerates the committed icon files (window icon PNGs, docs/assets/*.ico) from the SVG masters"
    dependsOn(renderIcons)
    val rendered = renderedIcons
    for ((variant, prefix) in listOf("colour" to "lighthouse-", "black" to "lighthouse-black-", "white" to "lighthouse-white-")) {
        from(rendered.map { it.dir("png/$variant") }) { include("*.png"); exclude("1024.png"); rename { prefix + it }; into("modules/app-desktop/src/main/resources/lh/app/icons") }
    }
    from(rendered.map { it.dir("ico") }) { include("*.ico"); into("docs/assets") }
    into(rootProject.layout.projectDirectory)
}
tasks.processResources { mustRunAfter("generateIcons") }
tasks.test {
    inputs.files(fileTree(iconAssets) { include("*.svg", "*.ico") }).withPropertyName("iconMasters").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(iconResources).withPropertyName("iconResources").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("lh.repo.root", rootProject.layout.projectDirectory.asFile.absolutePath)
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
    filter { includeTestsMatching("lh.app.MainFrameSmokeTest"); includeTestsMatching("lh.app.SettingsGuiTest"); includeTestsMatching("lh.app.proto.ProtoGuiTest"); includeTestsMatching("lh.app.proto.DesktopGapsGuiTest"); includeTestsMatching("lh.app.proto.SoapSocketIoMqttGuiTest"); includeTestsMatching("lh.app.TlsGuiTest"); includeTestsMatching("lh.app.GenAndIdpGuiTest"); includeTestsMatching("lh.app.VariableGuiTest"); includeTestsMatching("lh.app.SentRequestGuiTest"); includeTestsMatching("lh.app.session.SessionDesignerGuiTest"); includeTestsMatching("lh.app.CollectionTreeGuiTest"); includeTestsMatching("lh.app.EditorMenusGuiTest"); includeTestsMatching("lh.app.FolderBaseUrlGuiTest"); includeTestsMatching("lh.app.EditorFontGuiTest"); includeTestsMatching("lh.app.TitleBarGuiTest"); includeTestsMatching("lh.app.BodyViewerGuiTest"); includeTestsMatching("lh.app.EditorLanguagesGuiTest"); includeTestsMatching("lh.app.VariablesGuiTest"); includeTestsMatching("lh.app.FileDialogsGuiTest"); includeTestsMatching("lh.app.SidebarGuiTest"); includeTestsMatching("lh.app.VariablePopoverGuiTest"); includeTestsMatching("lh.app.CompletionGuiTest"); includeTestsMatching("lh.app.proto.sql.SqlGuiTest"); includeTestsMatching("lh.app.proto.sql.SqlInheritGuiTest"); includeTestsMatching("lh.app.proto.sql.DriverDownloadGuiTest"); includeTestsMatching("lh.app.ProxyGuiTest"); includeTestsMatching("lh.app.CoffeeGuiTest"); includeTestsMatching("lh.app.ExamplesGuiTest"); includeTestsMatching("lh.app.OAuthPanelGuiTest"); includeTestsMatching("lh.app.ConsoleGuiTest") }
    useJUnitPlatform()
}

tasks.withType<Test> { jvmArgs("--enable-native-access=ALL-UNNAMED") }

// Renders every protocol editor (GraphQL, gRPC, WebSocket, SSE, TCP) with a live result against local servers:
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:protoShots      -> docs/proto-*.png
tasks.register<JavaExec>("protoShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.proto.ProtoScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args(layout.projectDirectory.dir("docs").asFile.absolutePath, providers.gradleProperty("shot.theme").orElse("light").get())
}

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

// Renders the TLS screens: Preferences > Security, the trust card of a failed request, the collection's TLS tab.
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:tlsShots
tasks.register<JavaExec>("tlsShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.TlsScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val dir = layout.projectDirectory.dir("docs").asFile.absolutePath
    val theme = providers.gradleProperty("shot.theme").orElse("light")
    args("$dir/tls-security.png", "$dir/tls-failure-card.png", "$dir/tls-collection-tab.png", theme.get())
}

// Renders Preferences > Proxy with a successful Test against a local fake proxy.
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:proxyShots
tasks.register<JavaExec>("proxyShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.ProxyScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // -Pshot.detect=true: the Detect button with a made-up system PAC address, written to docs/proxy-detect.png
    val detect = providers.gradleProperty("shot.detect").orElse("false").get() == "true"
    args(layout.projectDirectory.file(if (detect) "docs/proxy-detect.png" else "docs/proxy-settings.png").asFile.absolutePath,
        providers.gradleProperty("shot.theme").orElse("light").get(), if (detect) "detect" else "")
}

// Fake MCP server and fake LLM providers for the MCP / AI editor tests (shared with proto-mcp, proto-ai and e2e).
kotlin.sourceSets["test"].kotlin.srcDir("../proto-mcp/src/testFixtures/kotlin")
kotlin.sourceSets["test"].kotlin.srcDir("../proto-ai/src/testFixtures/kotlin")

// Fake MQTT broker and fake Socket.IO server for the view-model tests, shared with the proto-mqtt / proto-socketio unit tests.
kotlin.sourceSets["test"].kotlin.srcDir("../proto-mqtt/src/testFixtures/kotlin")
kotlin.sourceSets["test"].kotlin.srcDir("../proto-socketio/src/testFixtures/kotlin")

// Negotiation designer: step-through run against a scripted mail server, widget checks and docs/session-designer.png.
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:sessionShots
tasks.register<JavaExec>("sessionShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.session.SessionScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args(layout.projectDirectory.file("docs/session-designer.png").asFile.absolutePath, providers.gradleProperty("shot.theme").orElse("light").get())
}

// Renders the `{{variable}}` value popover over the request editor (docs/var-hover.png, docs/var-hover-dark.png).
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:varShots
tasks.register<JavaExec>("varShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.VarHoverScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val dir = layout.projectDirectory.dir("docs").asFile.absolutePath
    args("$dir/var-hover.png", "$dir/var-hover-dark.png")
}

// Renders the Request tab (what was actually sent, after a redirect): docs/request-sent.png
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:sentShots
tasks.register<JavaExec>("sentShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.SentRequestScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args(layout.projectDirectory.file("docs/request-sent.png").asFile.absolutePath)
}

// Renders the Examples tab of a request with saved examples: docs/examples-tab.png
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:examplesShots
tasks.register<JavaExec>("examplesShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.ExamplesScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args(layout.projectDirectory.file("docs/examples-tab.png").asFile.absolutePath, providers.gradleProperty("shot.theme").orElse("light").get())
}

// Renders the OAuth 2.0 panel after a browser login against an in-process mock IdP: docs/oauth-panel.png
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:oauthShots
tasks.register<JavaExec>("oauthShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.OAuthScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args(layout.projectDirectory.file("docs/oauth-panel.png").asFile.absolutePath, providers.gradleProperty("shot.theme").orElse("light").get())
}

// Renders the SQL request, the connection helper and a failing statement: docs/sql-request.png, docs/sql-connection.png, docs/sql-error.png
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:sqlShots
tasks.register<JavaExec>("sqlShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.proto.sql.SqlScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args(layout.projectDirectory.dir("docs").asFile.absolutePath, providers.gradleProperty("shot.theme").orElse("light").get())
}

// Renders the main window with the "Buy me a coffee" button and its QR window: docs/coffee-button.png, docs/coffee-dialog.png
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:coffeeShots [-Pshot.theme=dark] [-Pshot.width=1180]
tasks.register<JavaExec>("coffeeShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.CoffeeScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val dir = layout.projectDirectory.dir("docs").asFile.absolutePath
    args(providers.gradleProperty("shot.button").orElse("$dir/coffee-button.png").get(), providers.gradleProperty("shot.dialog").orElse("$dir/coffee-dialog.png").get(), providers.gradleProperty("shot.theme").orElse("light").get(), providers.gradleProperty("shot.width").orElse("1180").get())
}

// Renders the combined title bar and the switcher row under it, light and dark: docs/title-bar.png, docs/title-bar-dark.png
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:titleBarShots
tasks.register<JavaExec>("titleBarShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.TitleBarScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val dir = layout.projectDirectory.dir("docs").asFile.absolutePath
    args(providers.gradleProperty("shot.light").orElse("$dir/title-bar.png").get(), providers.gradleProperty("shot.dark").orElse("$dir/title-bar-dark.png").get(), providers.gradleProperty("shot.width").orElse("1180").get(), providers.gradleProperty("shot.mode").orElse("combined").get())
}

// Renders the left panel's Variables, Scripts and History trees: docs/sidebar-variables.png, sidebar-scripts.png, sidebar-history.png
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:sidebarShots [-Pshot.width=300] [-Pshot.theme=dark]
tasks.register<JavaExec>("sidebarShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.SidebarScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args(layout.projectDirectory.dir("docs").asFile.absolutePath, providers.gradleProperty("shot.width").orElse("300").get(), providers.gradleProperty("shot.theme").orElse("light").get())
}

// Renders the response body's Hex and Image viewers, light and dark: docs/response-hex.png, response-image.png (+ -dark)
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:bodyShots
tasks.register<JavaExec>("bodyShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.BodyViewerScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val dir = layout.projectDirectory.dir("docs").asFile.absolutePath
    args("$dir/response-hex.png", "$dir/response-image.png", "$dir/response-hex-dark.png", "$dir/response-image-dark.png")
}

// Renders YAML / XML folded and unfolded, an HTTP message and code snippets: docs/lang-yaml-fold.png, lang-xml-fold.png, lang-http.png, lang-snippet.png
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:languageShots
tasks.register<JavaExec>("languageShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.LanguageScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args(layout.projectDirectory.dir("docs").asFile.absolutePath, providers.gradleProperty("shot.theme").orElse("light").get())
}

// Renders the Variables tab, By scope and Resolved: docs/variables-manager.png, docs/variables-resolved.png
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:variablesShots
tasks.register<JavaExec>("variablesShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.VariablesScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val dir = layout.projectDirectory.dir("docs").asFile.absolutePath
    args("$dir/variables-manager.png", "$dir/variables-resolved.png", providers.gradleProperty("shot.theme").orElse("light").get())
}

// Renders the Database tab of a folder's settings and a request that inherits its connection: docs/sql-folder-connection.png, docs/sql-inherited.png
//   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:sqlFolderShots
tasks.register<JavaExec>("sqlFolderShots") {
    group = "verification"
    dependsOn("testClasses")
    classpath = testRuntime
    mainClass.set("lh.app.proto.sql.SqlInheritScreenshotKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args(layout.projectDirectory.dir("docs").asFile.absolutePath, providers.gradleProperty("shot.theme").orElse("light").get())
}
kotlin.sourceSets["test"].kotlin.srcDir("../core-model/src/testFixtures/kotlin") // fake proxies
