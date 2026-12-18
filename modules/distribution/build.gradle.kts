import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.io.ByteArrayOutputStream
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import java.security.MessageDigest
import java.util.zip.ZipFile
import javax.inject.Inject
import org.gradle.process.ExecOperations

// Release artifacts (docs/spec/03-technical-spec.md §4, docs/packaging.md):
//   lighthouse-<ver>-all.jar               every native the QuickJS release provides (universal)
//   lighthouse-<ver>-<os>-<arch>.jar       one platform's natives (recommended download), from the SAME sources
// Natives are shared libraries only (never executables); `verifyFatJars` enforces that on the produced jars and
// `smokeTestFatJar` runs them with the real `java -jar`.
plugins { id("lighthouse.fatjar") }

dependencies {
    // The dispatcher starts the CLI or the desktop app; everything either needs at runtime (proto engines, natives, ...) follows transitively.
    implementation(projects.cli)
    implementation(projects.appDesktop)
    implementation(projects.coreModel)
    implementation(projects.nativeBridge)
    testImplementation(projects.storage)
    testImplementation(projects.coreModel)
}

// The launcher (src/launcher/java) must load on ANY JVM to explain "needs Java 24+", so it is compiled for Java 8 in its own
// dependency-free source set; everything else stays at the modules' bytecode level.
val launcherSources = sourceSets.create("launcher")
tasks.named<JavaCompile>(launcherSources.compileJavaTaskName) { options.release.set(8) }
dependencies { testImplementation(launcherSources.output) }

// Build-time packaging helpers (versions, templates, MSIX layout, asset rendering): their own source set so none of it rides in the jars.
val pkgtool = sourceSets.create("pkgtool")
dependencies {
    "pkgtoolImplementation"(libs.jsvg)
    testImplementation(pkgtool.output)
    testImplementation(libs.jsvg)
}

val lhVersion = providers.gradleProperty("lh.version").orElse("0.1.0-dev")
val hasQuickJsZip = providers.gradleProperty("lh.quickjs.zip").map { it.isNotBlank() }.orElse(false)

// Where :script-quickjs:extractQuickJsNatives writes native/<os>-<arch>/libqjs.<ext> (+ .sha256).
val nativesRoot = rootProject.layout.projectDirectory.dir("modules/script-quickjs/build/generated/natives/native")
/** Directories of sqlite-jdbc's bundled libraries (org/sqlite/native/<dir>/) that belong to each of our platform keys. */
val sqliteNativeDirs = mapOf(
    "linux-x86_64" to listOf("Linux/x86_64", "Linux-Musl/x86_64"), "linux-aarch64" to listOf("Linux/aarch64", "Linux-Musl/aarch64"),
    "macos-x86_64" to listOf("Mac/x86_64"), "macos-aarch64" to listOf("Mac/aarch64"),
    "windows-x86_64" to listOf("Windows/x86_64"), "windows-aarch64" to listOf("Windows/aarch64"),
)
val platformKeys = listOf("linux-x86_64", "linux-aarch64", "macos-x86_64", "macos-aarch64", "windows-x86_64", "windows-aarch64")

// Same mapping as lh.nativebridge.PlatformKey.current(); -Plh.dist.platform overrides (cross-building a flavor on another OS).
val hostPlatform: String = providers.gradleProperty("lh.dist.platform").orNull?.takeIf { it.isNotBlank() } ?: run {
    val osName = System.getProperty("os.name", "").lowercase()
    val os = when {
        osName.startsWith("windows") -> "windows"
        osName.startsWith("mac") || osName.contains("darwin") -> "macos"
        else -> "linux"
    }
    val arch = when (System.getProperty("os.arch", "").lowercase()) {
        "aarch64", "arm64" -> "aarch64"
        "amd64", "x86_64", "x64" -> "x86_64"
        else -> System.getProperty("os.arch", "unknown").lowercase()
    }
    "$os-$arch"
}

/** native/manifest.json for one flavor: which libraries (name, sha256, size) are inside, per platform. Deterministic. */
fun registerNativeManifest(classifier: String, key: String?): TaskProvider<Task> {
    val outDir = layout.buildDirectory.dir("generated/native-manifest/$classifier")
    val version = lhVersion
    val natives = nativesRoot
    return tasks.register("nativeManifest-$classifier") {
        dependsOn(":script-quickjs:extractQuickJsNatives")
        inputs.files(fileTree(natives))
        inputs.property("classifier", classifier)
        inputs.property("version", version)
        outputs.dir(outDir)
        doLast {
            val root = natives.asFile
            val platforms = (root.listFiles() ?: emptyArray())
                .filter { it.isDirectory && (key == null || it.name == key) }
                .sortedBy { it.name }
            val libs = platforms.flatMap { dir ->
                dir.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".sha256") }.sortedBy { it.name }.map { f ->
                    val sha = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
                    """    {"platform": "${dir.name}", "name": "${f.name}", "sha256": "$sha", "size": ${f.length()}}"""
                }
            }
            val json = buildString {
                appendLine("{")
                appendLine("""  "schema": 1,""")
                appendLine("""  "flavor": "$classifier",""")
                appendLine("""  "lighthouseVersion": "${version.get()}",""")
                appendLine("""  "libraries": [""")
                appendLine(libs.joinToString(",\n"))
                appendLine("  ]")
                appendLine("}")
            }
            val target = outDir.get().file("native/manifest.json").asFile
            target.parentFile.mkdirs()
            target.writeText(json)
        }
    }
}

/** Everything the universal and the per-platform jars share. [key] null = universal. */
fun ShadowJar.configureFatJar(classifier: String, key: String?, manifestTask: TaskProvider<Task>) {
    group = "distribution"
    description = if (key == null) "Universal fat JAR with every native platform" else "Fat JAR for $key only"
    archiveBaseName.set("lighthouse")
    archiveVersion.set(lhVersion)
    archiveClassifier.set(classifier)
    from(sourceSets.main.get().output)
    from(sourceSets.named("launcher").get().output)
    configurations.set(listOf(project.configurations.getByName("runtimeClasspath")))
    dependsOn(manifestTask)
    from(layout.buildDirectory.dir("generated/native-manifest/$classifier"))
    if (key != null) {
        // Only this platform's natives (plus the manifest we generate): no other platform's library may ride along.
        exclude { el ->
            val p = el.relativePath.pathString
            p.startsWith("native/") && p != "native/manifest.json" && !p.startsWith("native/$key/")
        }
        // sqlite-jdbc carries ~25 platforms' libraries under org/sqlite/native/<OS>/<arch>/: a per-platform jar keeps only its own (glibc and musl on Linux).
        val sqliteDirs = sqliteNativeDirs.getValue(key)
        exclude { el ->
            val p = el.relativePath.pathString
            p.startsWith("org/sqlite/native/") && !el.isDirectory && sqliteDirs.none { d -> p.startsWith("org/sqlite/native/$d/") }
        }
    }

    // Signed dependencies (bcprov!) break once repackaged: drop signatures. Module descriptors are meaningless in a fat jar.
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/*.EC", "META-INF/INDEX.LIST")
    exclude("module-info.class", "META-INF/versions/*/module-info.class")
    exclude("META-INF/maven/**", "META-INF/DEPENDENCIES")
    // ServiceLoader registrations (lh.exec.ProtocolEngine from five modules, grpc providers, ...) are MERGED, not overwritten.
    mergeServiceFiles()
    // Licence and notice texts are concatenated (Apache-2.0 requires NOTICE content to travel with the binary).
    append("META-INF/NOTICE")
    append("META-INF/NOTICE.txt")
    append("META-INF/LICENSE")
    append("META-INF/LICENSE.txt")
    // Duplicates: files a transformer merges must see EVERY copy (INCLUDE); for all other entries the first copy wins and
    // later ones are dropped, so the zip never holds two entries with one name. verifyShadingConflicts fails the build when
    // such a drop would discard DIFFERENT content, except for the explicitly listed benign cases.
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    eachFile {
        val p = relativePath.pathString
        val merged = p.startsWith("META-INF/services/") || p == "META-INF/NOTICE" || p == "META-INF/NOTICE.txt" || p == "META-INF/LICENSE" || p == "META-INF/LICENSE.txt"
        if (!merged) duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }

    isZip64 = true
    manifest {
        attributes(
            "Main-Class" to "lh.dist.Launcher",
            "Multi-Release" to "true",
            "Enable-Native-Access" to "ALL-UNNAMED",
            "Implementation-Title" to "Lighthouse",
            "Implementation-Version" to lhVersion.get(),
            "Lighthouse-Flavor" to classifier,
        )
    }
    val manifestJson = layout.buildDirectory.file("generated/native-manifest/$classifier/native/manifest.json")
    doFirst {
        // SHA of the natives (spec §4.2): the manifest lists every library's own sha256, so its digest pins them all.
        val sha = MessageDigest.getInstance("SHA-256").digest(manifestJson.get().asFile.readBytes()).joinToString("") { "%02x".format(it) }
        manifest.attributes(mapOf("Lighthouse-Natives-Sha256" to sha))
    }
}

val allManifest = registerNativeManifest("all", null)
tasks.shadowJar { configureFatJar("all", null, allManifest) }

val platformJars: Map<String, TaskProvider<ShadowJar>> = platformKeys.associateWith { key ->
    val manifestTask = registerNativeManifest(key, key)
    tasks.register<ShadowJar>("fatJar-$key") {
        configureFatJar(key, key, manifestTask)
        // Nothing to ship for a platform the QuickJS source did not provide.
        val keyDir = nativesRoot.dir(key)
        onlyIf { keyDir.asFile.isDirectory }
    }
}

tasks.register("fatJars") {
    group = "distribution"
    description = "Builds the universal jar and every per-platform jar (the release set)"
    dependsOn(tasks.shadowJar)
    platformJars.values.forEach { dependsOn(it) }
}

// `build` produces what CI smoke-tests: the universal jar and this host's platform jar.
tasks.assemble {
    dependsOn(tasks.shadowJar)
    platformJars[hostPlatform]?.let { dependsOn(it) }
}

// Explicit duplicate policy: an entry present in several inputs is fine only if shading merges/drops it (services, notices,
// signatures, module descriptors, maven metadata) or the bytes are identical. A same-named entry with DIFFERENT bytes would
// make the winner arbitrary, so it fails the build. Scans the inputs, not the output, so nothing is hidden by shading.
val verifyShadingConflicts = tasks.register("verifyShadingConflicts") {
    group = "verification"
    description = "Fails if two shaded inputs contain the same entry with different content and shading does not merge it"
    val shadedInputs: FileCollection = configurations.runtimeClasspath.get()
    val marker = layout.buildDirectory.file("verification/shading-conflicts.txt")
    inputs.files(shadedInputs)
    outputs.file(marker)
    doLast {
        // Merged or dropped by the shading configuration (services merged; notices appended; the rest excluded).
        val mergedOrDropped = listOf(
            Regex("META-INF/services/.+"), Regex("META-INF/(NOTICE|LICENSE)(\\.txt)?"), Regex("META-INF/MANIFEST\\.MF"),
            Regex("META-INF/.*\\.(SF|DSA|RSA|EC)"), Regex("META-INF/INDEX\\.LIST"), Regex("META-INF/DEPENDENCIES"),
            Regex("module-info\\.class"), Regex("META-INF/versions/[^/]+/module-info\\.class"), Regex("META-INF/maven/.*"),
        )
        // Different bytes, same name, first copy wins, and that is harmless (each with the reason):
        val benign = listOf(
            Regex("META-INF/proguard/.+") to "ProGuard rule snippets shipped by guava and graphql-java; only read by ProGuard",
            Regex("(META-INF/versions/[^/]+/)?OSGI-INF/.+") to "OSGi bundle metadata and localisation; only read by an OSGi container",
            Regex("google/protobuf/[a-z_]+\\.proto") to "well-known .proto sources: protobuf-java and Wire each bundle a copy (identical apart from comments, except a newer descriptor.proto in Wire, which parses them); the Wire copy is the intended winner and JarContentTest asserts it",
        )
        val seen = HashMap<String, Pair<String, String>>()
        val conflicts = sortedMapOf<String, MutableSet<String>>()
        val benignHits = sortedMapOf<String, Int>()
        var identical = 0
        shadedInputs.files.filter { it.isFile && it.name.endsWith(".jar") }.forEach { jar ->
            ZipFile(jar).use { zip ->
                zip.entries().asSequence().filter { !it.isDirectory }.forEach { e ->
                    if (mergedOrDropped.any { r -> r.matches(e.name) }) return@forEach
                    val sig = "${e.crc}/${e.size}"
                    val prev = seen.putIfAbsent(e.name, sig to jar.name) ?: return@forEach
                    if (prev.first == sig) { identical++; return@forEach }
                    val why = benign.firstOrNull { (r, _) -> r.matches(e.name) }
                    if (why != null) benignHits.merge(why.second, 1, Int::plus)
                    else conflicts.getOrPut(e.name) { sortedSetOf(prev.second) }.add(jar.name)
                }
            }
        }
        val report = buildString {
            appendLine("identical duplicates (first copy wins, harmless): $identical")
            benignHits.forEach { (why, n) -> appendLine("benign differing duplicates: $n  ($why)") }
            appendLine("conflicting duplicates: ${conflicts.size}")
            conflicts.forEach { (n, jars) -> appendLine("  $n  <- ${jars.joinToString(", ")}") }
        }
        marker.get().asFile.also { it.parentFile.mkdirs() }.writeText(report)
        if (conflicts.isNotEmpty()) throw GradleException("shading would drop DIFFERENT content for ${conflicts.size} entries:\n" + report)
        logger.lifecycle(report.trim())
    }
}
tasks.withType<ShadowJar>().configureEach { dependsOn(verifyShadingConflicts) }

// ---- verification: static checks on the jars and real `java -jar` smoke runs -------------------------------------------------
// Both need the built jars, so they are separate tasks (not part of the module's plain `test`) that `check` pulls in.
tasks.test { exclude("**/JarContentTest*", "**/FatJarSmokeTest*", "**/IconsZipTest*") }

// -Plh.verify.allFlavors, or CI=true (set by GitHub Actions), makes verifyFatJars scan EVERY per-platform jar (what ships), not just this host's.
val verifyEveryFlavor = providers.gradleProperty("lh.verify.allFlavors").map { true }.orElse(providers.environmentVariable("CI").map { true }).orElse(false).get()

fun registerJarTest(taskName: String, text: String, testClass: String, everyFlavor: Boolean) = tasks.register<Test>(taskName) {
    group = "verification"
    description = text
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter { includeTestsMatching(testClass) }
    val allJar = tasks.shadowJar.flatMap { it.archiveFile }
    val flavorJars = (if (everyFlavor) platformJars.values.toList() else listOfNotNull(platformJars[hostPlatform])).map { jar -> jar.flatMap { it.archiveFile } }
    dependsOn(tasks.shadowJar)
    (if (everyFlavor) platformJars.values.toList() else listOfNotNull(platformJars[hostPlatform])).forEach { dependsOn(it) }
    inputs.files(allJar)
    flavorJars.forEach { inputs.files(it) }
    val version = lhVersion
    val natives = hasQuickJsZip
    doFirst {
        // The universal jar always; plus the per-platform jars that were built (a flavor whose QuickJS natives do not exist is skipped).
        val jars = listOf(allJar.get().asFile) + flavorJars.map { it.get().asFile }.filter { it.isFile }
        systemProperty("lh.smoke.jars", jars.joinToString(File.pathSeparator) { it.absolutePath })
        systemProperty("lh.smoke.version", version.get())
        systemProperty("lh.smoke.requireNatives", natives.get().toString())
    }
}
val verifyFatJars = registerJarTest("verifyFatJars", "Scans the produced jars: shared libraries only (no executables), flavor split, merged services, manifest", "lh.dist.JarContentTest", verifyEveryFlavor)
val smokeTestFatJar = registerJarTest("smokeTestFatJar", "Runs the produced jars with the real `java -jar`: version, doctor, a scripted collection run, ServiceLoader", "lh.dist.FatJarSmokeTest", everyFlavor = false)
smokeTestFatJar.configure { mustRunAfter(verifyFatJars) }
tasks.check { dependsOn(verifyFatJars, smokeTestFatJar) }

// ---- the icon set released next to the jars -------------------------------------------------------------------------------------
// lighthouse-icons-<version>.zip: svg/ (the masters), png/<variant>/<size>.png, ico/, icns/, README.txt. The pictures are rendered from
// the masters in docs/assets by :app-desktop:renderIcons (pure JVM). `releaseIcons` also lays out the files the release publishes at top level:
// the zip, lighthouse.ico, lighthouse.svg and lighthouse.png (512 px).
val iconAssets = rootProject.layout.projectDirectory.dir("docs/assets")
val renderedIcons = rootProject.layout.projectDirectory.dir("modules/app-desktop/build/icons")
val iconsReadme = tasks.register("iconsReadme") {
    val out = layout.buildDirectory.file("generated/icons/README.txt")
    val version = lhVersion
    inputs.property("version", version)
    outputs.file(out)
    doLast {
        out.get().asFile.also { it.parentFile.mkdirs() }.writeText("""
            Lighthouse icons ${version.get()}

            Lighthouse is an API client IDE: https://github.com/alfu32/lighthouse
            Licence: the icons are part of Lighthouse and are used under the licence of the Lighthouse project (see the repository).

            Variants (the file name part used below is in brackets)
              colour [colour]            night-blue rounded tile, red and white tower, yellow lantern; the application icon
              black [black]              one-colour glyph, black on transparent (for light surfaces)
              white [white]              one-colour glyph, white on transparent (for dark surfaces)
              mono-tile [mono-tile]      white glyph on a black rounded tile
              mono-tile-light [mono-tile-light]  black glyph on a white rounded tile with a thin black outline
              symbolic (svg only)        black glyph painted with currentColor, so the host (CSS, GTK, Qt) sets the colour

            Contents
              svg/    the masters. lighthouse-icon.svg is the colour one; lighthouse-icon-<variant>.svg the others.
                      The "-small" masters are simplified for 24 px and below and are what the PNG and ICO sizes up to 24 use.
              png/<variant>/<size>.png   16, 20, 24, 32, 40, 48, 64, 128, 256, 512 and 1024 px, transparent background
              ico/    lighthouse.ico (colour) and lighthouse-<variant>.ico: 16, 20, 24, 32, 40, 48, 64, 128 and 256 px
                      (BMP pictures up to 128 px, PNG at 256 px) for Windows
              icns/   lighthouse.icns (colour) and lighthouse-<variant>.icns for macOS

            Rendering is reproducible: the files are generated from the svg/ masters by the Lighthouse build.
        """.trimIndent() + "\n")
    }
}
val iconsZip = tasks.register<Zip>("iconsZip") {
    group = "distribution"
    description = "lighthouse-icons-<version>.zip: svg, png, ico and icns of every icon variant"
    dependsOn(":app-desktop:renderIcons", iconsReadme)
    archiveBaseName.set("lighthouse-icons")
    archiveVersion.set(lhVersion)
    destinationDirectory.set(layout.buildDirectory.dir("libs"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from(iconAssets) { include("lighthouse-icon*.svg"); into("svg") }
    from(renderedIcons.dir("png")) { into("png") }
    from(renderedIcons.dir("ico")) { into("ico") }
    from(renderedIcons.dir("icns")) { into("icns") }
    from(iconsReadme.map { layout.buildDirectory.file("generated/icons/README.txt") })
}
tasks.register<Sync>("releaseIcons") {
    group = "distribution"
    description = "The icon files the release publishes: the zip plus lighthouse.ico, lighthouse.svg, lighthouse.png (512 px)"
    dependsOn(iconsZip, ":app-desktop:renderIcons")
    into(layout.buildDirectory.dir("release-icons"))
    from(iconsZip.flatMap { it.archiveFile })
    from(renderedIcons.file("ico/lighthouse.ico"))
    from(iconAssets.file("lighthouse-icon.svg").asFile) { rename { "lighthouse.svg" } }
    from(renderedIcons.file("png/colour/512.png").asFile) { rename { "lighthouse.png" } }
}
tasks.assemble { dependsOn(iconsZip) }
val verifyIconsZip = tasks.register<Test>("verifyIconsZip") {
    group = "verification"
    description = "Lists the icon zip: every variant at every size in every format, masters, README"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter { includeTestsMatching("lh.dist.IconsZipTest") }
    val zip = iconsZip.flatMap { it.archiveFile }
    inputs.files(zip)
    val version = lhVersion
    doFirst {
        systemProperty("lh.icons.zip", zip.get().asFile.absolutePath)
        systemProperty("lh.icons.version", version.get())
    }
}
tasks.check { dependsOn(verifyIconsZip) }

// ---- native packages: runtime image, app image (docs/packaging.md "Native packages", packaging/) ----------------------------------
// Host platform only (jlink and jpackage cannot cross-build). None of these tasks is part of `build`/`check`; CI's packages.yml and
// the release run them. Layout under build/packaging/: modules-computed.txt, runtime/, app-input/, app-image/lighthouse/.

/** Runs one external command (jdeps, jlink, jpackage ...) with the output captured to a file and echoed on failure. */
abstract class RunTool @Inject constructor(private val ops: ExecOperations) : DefaultTask() {
    @get:Input abstract val command: ListProperty<String>
    /** Directories removed before the run (jlink and jpackage refuse an existing output). */
    @get:Internal abstract val cleanFirst: ListProperty<Directory>
    @get:Optional @get:OutputFile abstract val stdoutFile: RegularFileProperty
    @TaskAction fun run() {
        cleanFirst.get().forEach { it.asFile.deleteRecursively() }
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val result = ops.exec {
            // an argument "@file:<path>" is replaced by that file's trimmed content at run time (output of an earlier task)
            commandLine(command.get().map { if (it.startsWith("@file:")) File(it.removePrefix("@file:")).readText().trim() else it })
            standardOutput = out; errorOutput = err; isIgnoreExitValue = true
        }
        if (stdoutFile.isPresent) stdoutFile.get().asFile.also { it.parentFile.mkdirs() }.writeText(out.toString())
        if (result.exitValue != 0) throw GradleException("`${command.get().joinToString(" ")}` failed with exit ${result.exitValue}\n$out\n$err")
        logger.info(err.toString())
    }
}

val packagingDir = layout.buildDirectory.dir("packaging")
val packagingRoot = rootProject.layout.projectDirectory.dir("packaging")
val isWindows = hostPlatform.startsWith("windows")
val isMac = hostPlatform.startsWith("macos")
val buildJdk = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }.map { it.metadata.installationPath.asFile }
fun jdkTool(name: String) = buildJdk.map { File(it, "bin/$name" + if (isWindows) ".exe" else "").absolutePath }
val hostJar = platformJars.getValue(hostPlatform)

/** `java -cp <pkgtool classes> lh.dist.pkg.PackagingToolKt <args>` as a command line (the build JDK runs our own small tool). */
fun pkgToolCommand(args: Provider<List<String>>): Provider<List<String>> =
    jdkTool("java").zip(pkgtool.runtimeClasspath.elements.map { els -> els.joinToString(File.pathSeparator) { it.asFile.absolutePath } }) { java, cp -> listOf(java, "-cp", cp, "lh.dist.pkg.PackagingToolKt") }
        .zip(args) { a, b -> a + b }
fun RunTool.usesPkgTool() { dependsOn(pkgtool.classesTaskName); inputs.files(pkgtool.runtimeClasspath) }

val computeRuntimeModules = tasks.register<RunTool>("computeRuntimeModules") {
    group = "distribution"
    description = "jdeps over the host platform fat JAR: the JDK modules it needs (build/packaging/modules-computed.txt)"
    dependsOn(hostJar)
    inputs.file(hostJar.flatMap { it.archiveFile })
    command.set(jdkTool("jdeps").zip(hostJar.flatMap { it.archiveFile }) { jdeps, jar ->
        listOf(jdeps, "--print-module-deps", "--ignore-missing-deps", "--multi-release", "25", jar.asFile.absolutePath)
    })
    stdoutFile.set(packagingDir.map { it.file("modules-computed.txt") })
}

val verifyRuntimeModules = tasks.register<Test>("verifyRuntimeModules") {
    group = "verification"
    description = "Fails when jdeps reports a JDK module that packaging/runtime-modules.txt does not list"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter { includeTestsMatching("lh.dist.pkg.RuntimeModulesTest") }
    dependsOn(computeRuntimeModules)
    val computed = packagingDir.map { it.file("modules-computed.txt") }
    val expected = packagingRoot.file("runtime-modules.txt")
    inputs.file(computed); inputs.file(expected)
    doFirst {
        systemProperty("lh.modules.computed", computed.get().asFile.absolutePath)
        systemProperty("lh.modules.expected", expected.asFile.absolutePath)
    }
}
tasks.test { exclude("**/RuntimeModulesTest*", "**/AppImageSmokeTest*") }

fun moduleNames(file: RegularFile): Provider<List<String>> = providers.fileContents(file).asText.map { text ->
    text.lineSequence().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.flatMap { it.split(',').asSequence() }.map { it.trim() }.filter { it.isNotEmpty() }.toList()
}

val runtimeImage = tasks.register<RunTool>("runtimeImage") {
    group = "distribution"
    description = "jlink: a trimmed JDK runtime (modules from packaging/runtime-modules.txt + runtime-extra-modules.txt) in build/packaging/runtime"
    dependsOn(verifyRuntimeModules)
    val modules = moduleNames(packagingRoot.file("runtime-modules.txt")).zip(moduleNames(packagingRoot.file("runtime-extra-modules.txt"))) { a, b -> (a + b).distinct().sorted() }
    val outDir = packagingDir.map { it.dir("runtime") }
    inputs.files(packagingRoot.file("runtime-modules.txt"), packagingRoot.file("runtime-extra-modules.txt"))
    inputs.property("jdk", buildJdk.map { it.absolutePath + System.getProperty("java.version") })
    outputs.dir(outDir)
    cleanFirst.add(outDir)
    command.set(jdkTool("jlink").zip(modules) { jlink, mods ->
        listOf(jlink, "--add-modules", mods.joinToString(","), "--strip-debug", "--no-header-files", "--no-man-pages", "--compress", "zip-6",
            "--output", outDir.get().asFile.absolutePath)
    })
}

// jpackage input: nothing but the platform jar (never the universal one).
val appImageInput = tasks.register<Sync>("appImageInput") {
    from(hostJar.flatMap { it.archiveFile })
    into(packagingDir.map { it.dir("app-input") })
}

// 0.1.0-alpha.16 -> 1.1.116 (jpackage on Windows/macOS needs plain numbers); the mapping and its ordering test are lh.dist.pkg.PackageVersion.
val jpackageVersion = tasks.register<RunTool>("jpackageVersion") {
    usesPkgTool()
    val v = lhVersion
    inputs.property("version", v)
    command.set(pkgToolCommand(v.map { listOf("version-jpackage", it) }))
    stdoutFile.set(packagingDir.map { it.file("jpackage-version.txt") })
}

val appImageName = "lighthouse"
val appImageDir = packagingDir.map { it.dir("app-image/$appImageName") }
val packageIcon: Provider<RegularFile> = when {
    isWindows -> rootProject.layout.projectDirectory.file("docs/assets/lighthouse.ico")
    isMac -> rootProject.layout.projectDirectory.file("modules/app-desktop/build/icons/icns/lighthouse.icns")
    else -> rootProject.layout.projectDirectory.file("modules/app-desktop/src/main/resources/lh/app/icons/lighthouse-256.png")
}.let { provider { it } }

// The console launcher `lh`: same jar and main class, `lh.launcher=cli` so that no arguments print help (lh.dist.Main) and, on Windows, a console.
val lhLauncherProps = tasks.register("lhLauncherProperties") {
    val out = packagingDir.map { it.file("lh-launcher.properties") }
    outputs.file(out)
    val icon = packageIcon
    val win = isWindows
    doLast {
        out.get().asFile.also { it.parentFile.mkdirs() }.writeText(buildString {
            appendLine("description=Lighthouse command line")
            appendLine("java-options=-Dlh.launcher=cli --enable-native-access=ALL-UNNAMED")
            if (win) appendLine("win-console=true")
            appendLine("icon=" + icon.get().asFile.absolutePath.replace("\\", "/"))
        })
    }
}

val appImage = tasks.register<RunTool>("appImage") {
    group = "distribution"
    description = "jpackage --type app-image from the runtime image and the host platform jar: launchers `lighthouse` (desktop) and `lh` (command line)"
    dependsOn(runtimeImage, appImageInput, lhLauncherProps, jpackageVersion)
    val version = lhVersion
    val destParent = packagingDir.map { it.dir("app-image") }
    inputs.dir(packagingDir.map { it.dir("runtime") })
    inputs.file(hostJar.flatMap { it.archiveFile })
    inputs.file(packageIcon)
    inputs.property("version", version)
    outputs.dir(appImageDir)
    cleanFirst.add(destParent)
    command.set(jdkTool("jpackage").zip(hostJar.flatMap { it.archiveFile }) { jpackage, jar ->
        // The numeric version jpackage and the stores need: see lh.dist.pkg.PackageVersion (docs/packaging.md).
        val numeric = "@file:" + packagingDir.get().file("jpackage-version.txt").asFile.absolutePath
        listOf(jpackage, "--type", "app-image", "--name", appImageName, "--dest", destParent.get().asFile.absolutePath,
            "--input", packagingDir.get().dir("app-input").asFile.absolutePath, "--main-jar", jar.asFile.name, "--main-class", "lh.dist.Launcher",
            "--runtime-image", packagingDir.get().dir("runtime").asFile.absolutePath,
            "--app-version", numeric, "--vendor", "K3D0", "--copyright", "K3D0", "--description", "Lighthouse: API client with a desktop app and the lh command line",
            "--icon", packageIcon.get().asFile.absolutePath,
            "--java-options", "-Dlh.launcher=gui", "--java-options", "--enable-native-access=ALL-UNNAMED",
            "--add-launcher", "lh=" + packagingDir.get().file("lh-launcher.properties").asFile.absolutePath)
    })
}

val smokeTestAppImage = tasks.register<Test>("smokeTestAppImage") {
    group = "verification"
    description = "Runs the packaged launchers: lh version, lh doctor, lh without arguments (help), and the desktop launcher for a few seconds (under xvfb when there is no display)"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter { includeTestsMatching("lh.dist.pkg.AppImageSmokeTest") }
    dependsOn(appImage)
    inputs.dir(appImageDir)
    val version = lhVersion
    val win = isWindows
    val imageDir = appImageDir
    doFirst {
        systemProperty("lh.appimage.dir", imageDir.get().asFile.absolutePath)
        systemProperty("lh.smoke.version", version.get())
        systemProperty("lh.appimage.windows", win.toString())
    }
}

// ---- AppImage (Linux): packaging/appimage ---------------------------------------------------------------------------------------
val appImageIcons = rootProject.layout.projectDirectory.dir("modules/app-desktop/src/main/resources/lh/app/icons")
val linuxArch = hostPlatform.substringAfter("linux-", "")   // x86_64 | aarch64 ("" off Linux)

val appStreamMetainfo = tasks.register<RunTool>("appStreamMetainfo") {
    group = "distribution"
    description = "Renders packaging/appimage/*.appdata.xml.in for this version (release entry, date)"
    usesPkgTool()
    val v = lhVersion
    val template = packagingRoot.file("appimage/io.github.alfu32.lighthouse.appdata.xml.in")
    val out = packagingDir.map { it.file("appimage/lighthouse.appdata.xml") }
    inputs.file(template); inputs.property("version", v)
    // a reproducible date: SOURCE_DATE_EPOCH when set, else today (UTC)
    val date = providers.environmentVariable("SOURCE_DATE_EPOCH").map { Instant.ofEpochSecond(it.toLong()).atZone(ZoneOffset.UTC).toLocalDate().toString() }
        .orElse(providers.provider { LocalDate.now(ZoneOffset.UTC).toString() })
    inputs.property("date", date)
    outputs.file(out)
    command.set(pkgToolCommand(v.zip(date) { ver, d -> listOf("appstream", "--template", template.asFile.absolutePath, "--version", ver, "--date", d, "--out", out.get().asFile.absolutePath) }))
}

val appImageToolDir = packagingDir.map { it.dir("tools") }
val fetchAppImageTool = tasks.register<RunTool>("fetchAppImageTool") {
    description = "Downloads the pinned appimagetool + type2 runtime for this Linux architecture and checks the committed SHA-256s"
    val script = packagingRoot.file("appimage/fetch-appimagetool.sh")
    inputs.files(script, packagingRoot.file("appimage/appimagetool.sha256"))
    outputs.upToDateWhen { false }
    val onLinux = linuxArch.isNotEmpty()
    onlyIf { onLinux }
    command.set(listOf("sh", script.asFile.absolutePath, appImageToolDir.get().asFile.absolutePath, linuxArch))
    stdoutFile.set(packagingDir.map { it.file("tools/path.txt") })
}

val appImagePackage = tasks.register<RunTool>("appImagePackage") {
    group = "distribution"
    description = "Linux only: the AppDir and Lighthouse-<version>-<arch>.AppImage (+ .zsync) in build/packaging/appimage-out"
    val onLinux = linuxArch.isNotEmpty()
    onlyIf { onLinux }
    dependsOn(appImage, appStreamMetainfo, fetchAppImageTool)
    val v = lhVersion
    val outDir = packagingDir.map { it.dir("appimage-out") }
    val script = packagingRoot.file("appimage/build-appimage.sh")
    inputs.files(script, packagingRoot.file("appimage/AppRun"), packagingRoot.file("appimage/lighthouse-ce.desktop"))
    inputs.dir(appImageDir); inputs.file(packagingDir.map { it.file("appimage/lighthouse.appdata.xml") })
    inputs.property("version", v)
    outputs.dir(outDir)
    cleanFirst.add(outDir)
    command.set(v.map { ver ->
        listOf("sh", script.asFile.absolutePath, "--app-image", appImageDir.get().asFile.absolutePath,
            "--metainfo", packagingDir.get().file("appimage/lighthouse.appdata.xml").asFile.absolutePath, "--version", ver, "--arch", linuxArch,
            "--out", outDir.get().asFile.absolutePath, "--appimagetool", appImageToolDir.get().file("appimagetool-$linuxArch.AppImage").asFile.absolutePath,
            "--icons", appImageIcons.asFile.absolutePath)
    })
}

// ---- MSIX (Windows): packaging/msix ---------------------------------------------------------------------------------------------
// `msixLayout` is plain JVM work (manifest, rendered logos, copy of the app image) and also runs on Linux for tests with
// -Plh.msix.appImage=<dir> -Plh.msix.arch=x64|arm64; `makeappx` itself runs on Windows (packaging/msix/build-msix.ps1, see packages.yml).
val msixArch = providers.gradleProperty("lh.msix.arch").orElse(if (hostPlatform == "windows-aarch64") "arm64" else "x64")
val msixAppImage = providers.gradleProperty("lh.msix.appImage").map { rootProject.layout.projectDirectory.dir(it).asFile }
val msixLayout = tasks.register<RunTool>("msixLayout") {
    group = "distribution"
    description = "MSIX package layout (AppxManifest.xml, Assets, App/) in build/packaging/msix-layout"
    usesPkgTool()
    if (!msixAppImage.isPresent) dependsOn(appImage)
    val v = lhVersion
    val out = packagingDir.map { it.dir("msix-layout") }
    val template = packagingRoot.file("msix/AppxManifest.xml.in")
    val assets = rootProject.layout.projectDirectory.dir("docs/assets")
    inputs.file(template); inputs.dir(assets); inputs.property("version", v); inputs.property("arch", msixArch)
    val overrideImage = msixAppImage
    val defaultImage = appImageDir
    inputs.dir(overrideImage.orElse(defaultImage.map { it.asFile }))
    outputs.dir(out)
    cleanFirst.add(out)
    command.set(pkgToolCommand(v.zip(msixArch) { ver, arch ->
        listOf("msix-layout", "--app-image", (overrideImage.orNull ?: defaultImage.get().asFile).absolutePath, "--out", out.get().asFile.absolutePath,
            "--version", ver, "--arch", arch, "--assets", assets.asFile.absolutePath, "--template", template.asFile.absolutePath)
    }))
}

// ---- snap (Linux): packaging/snap ------------------------------------------------------------------------------------------------
// `snapProject` lays out the snapcraft project (snap/snapcraft.yaml + payload/ = the app image); snapcraft itself runs in CI
// (snapcore/action-build) or by hand: `cd modules/distribution/build/packaging/snap-project && snapcraft pack`.
val snapProject = tasks.register<RunTool>("snapProject") {
    group = "distribution"
    description = "Linux only: build/packaging/snap-project (snapcraft.yaml, desktop file, icon, payload = the jpackage app image)"
    val onLinux = linuxArch.isNotEmpty()
    onlyIf { onLinux }
    dependsOn(appImage)
    val v = lhVersion
    val outDir = packagingDir.map { it.dir("snap-project") }
    val script = packagingRoot.file("snap/prepare-snap.sh")
    inputs.dir(packagingRoot.dir("snap")); inputs.dir(appImageDir); inputs.property("version", v)
    outputs.dir(outDir)
    command.set(v.map { ver ->
        listOf("sh", script.asFile.absolutePath, "--app-image", appImageDir.get().asFile.absolutePath, "--icons", appImageIcons.asFile.absolutePath,
            "--version", ver, "--out", outDir.get().asFile.absolutePath)
    })
}
