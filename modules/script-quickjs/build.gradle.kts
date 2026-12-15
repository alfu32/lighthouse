import java.security.MessageDigest
import java.util.zip.ZipFile

plugins { id("lighthouse.kotlin-library") }

dependencies {
    api(projects.coreModel)
    api(projects.nativeBridge)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    testImplementation("org.junit.platform:junit-platform-launcher") // NativeSmoke replays test classes in a child JVM
}

// Bundle ONLY the QuickJS shared libraries (libqjs.so/.dylib/.dll) (ADR-003 audit). Executables (qjs/qjs.exe),
// static libs and the JNI shim are deliberately skipped. Output layout (what NativeLoader expects):
//   native/<os>-<arch>/libqjs.<ext> (+ libqjs.<ext>.sha256)
// Two sources:
//   -Plh.quickjs.zip=<path>  release asset `quickjs-ffi-libraries.zip` (github.com/alfu32/quickjs), layout dlls/<arch>/qjs.<ext>; PREFERRED when set (CI)
//   -Plh.quickjs.jar=<path>  quickjs-embed.jar (default ~/Development/orchestra/lib/quickjs-embed.jar)
val quickJsZip: String? = providers.gradleProperty("lh.quickjs.zip").orNull?.takeIf { it.isNotBlank() }
val quickJsEmbedJar: String = providers.gradleProperty("lh.quickjs.jar")
    .orElse(providers.systemProperty("user.home").map { "$it/Development/orchestra/lib/quickjs-embed.jar" })
    .get()
val nativesDir = layout.buildDirectory.dir("generated/natives")

val extractQuickJsNatives = tasks.register("extractQuickJsNatives") {
    val zipPath = quickJsZip
    val jarPath = quickJsEmbedJar
    val out = nativesDir
    inputs.property("zipPath", zipPath ?: "")
    inputs.property("jarPath", jarPath)
    (zipPath?.let(::File) ?: File(jarPath)).takeIf { it.isFile }?.let { inputs.file(it) }
    outputs.dir(out)
    doLast {
        val root = out.get().asFile
        root.deleteRecursively()
        fun emit(key: String, file: String, bytes: ByteArray) {
            val dir = File(root, "native/$key").apply { mkdirs() }
            File(dir, file).writeBytes(bytes)
            val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            File(dir, "$file.sha256").writeText(sha)
        }
        if (zipPath != null) {
            val zf = File(zipPath)
            if (!zf.isFile) throw GradleException("-Plh.quickjs.zip=$zipPath does not exist")
            // Fixed whitelist of names: output paths are built from captured groups only, never from the entry name (no zip-slip).
            val extToOs = mapOf("so" to "linux", "dylib" to "macos", "dll" to "windows")
            val pattern = Regex("""dlls/(x86_64|aarch64)/qjs\.(so|dylib|dll)""")
            var n = 0
            ZipFile(zf).use { zip ->
                zip.entries().asSequence().forEach { e ->
                    val m = pattern.matchEntire(e.name) ?: return@forEach
                    val (arch, ext) = m.destructured
                    emit("${extToOs.getValue(ext)}-$arch", "libqjs.$ext", zip.getInputStream(e).use { it.readBytes() }); n++
                }
            }
            if (n == 0) throw GradleException("$zipPath contains no dlls/<arch>/qjs.<ext> entries")
            logger.lifecycle("QuickJS natives: extracted $n libraries from zip $zipPath")
            return@doLast
        }
        val jar = File(jarPath)
        if (!jar.isFile) {
            logger.warn("QuickJS embed jar not found at $jarPath; native QuickJS tests will be skipped. Set -Plh.quickjs.zip=<path> or -Plh.quickjs.jar=<path>.")
            return@doLast
        }
        val pattern = Regex("""native/([a-z]+-[a-z0-9_]+)/quickjs/(?:lib|bin)/(libqjs\.(?:so|dylib|dll))""")
        ZipFile(jar).use { zip ->
            zip.entries().asSequence().forEach { e ->
                val m = pattern.matchEntire(e.name) ?: return@forEach
                val (key, file) = m.destructured
                emit(key, file, zip.getInputStream(e).use { it.readBytes() })
            }
        }
    }
}
sourceSets.main { resources.srcDir(files(nativesDir).builtBy(extractQuickJsNatives)) }

tasks.withType<Test> {
    val smokeDir = layout.buildDirectory.dir("smoke").get().asFile
    val hsErrDir = layout.buildDirectory.dir("hs_err").get().asFile
    val smokeFlag = providers.gradleProperty("smoke").orElse("false")
    val testClasspath = sourceSets["test"].runtimeClasspath
    // Native crash attribution: hs_err logs and smoke progress files go to known, uploadable directories.
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-XX:ErrorFile=${hsErrDir.path}/hs_err_pid%p.log")
    systemProperty("lh.smoke.dir", smokeDir.path)
    systemProperty("lh.smoke", smokeFlag.get())
    providers.gradleProperty("smoke.only").orNull?.let { systemProperty("lh.smoke.only", it) }
    providers.gradleProperty("test.java").orNull?.let { executable = it }   // debug: run tests under a copied java.exe that has Windows page heap enabled via IFEO
    val traceFlag = providers.gradleProperty("trace").orElse("false")
    doFirst {
        smokeDir.mkdirs(); hsErrDir.mkdirs()
        if (traceFlag.get() == "true") systemProperty("lh.trace", File(smokeDir, "trace-gradle.bin").path)
        systemProperty("lh.smoke.classpath", testClasspath.asPath)
    }
    testLogging { showStandardStreams = true; events("started", "passed", "failed", "skipped") }
    afterSuite(KotlinClosure2<TestDescriptor, TestResult, Unit>({ d, r -> if (d.parent == null) println("SUITE DONE ${r.resultType} tests=${r.testCount} failed=${r.failedTestCount}") }))
}
