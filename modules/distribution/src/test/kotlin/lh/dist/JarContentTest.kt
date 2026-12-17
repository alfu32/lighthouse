package lh.dist

import lh.dist.TestJars.manifestAttribute
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Static checks on the produced jars (no JVM is started): the release rule "shared libraries only, never executables",
 * the flavor split, and that shading kept what ServiceLoader needs.
 */
class JarContentTest {
    private val jars get() = TestJars.jars.also { assertTrue(it.isNotEmpty(), "no jars given: run through Gradle (:distribution:verifyFatJars)") }

    private fun entries(jar: Path): Map<String, ByteArray> = ZipFile(jar.toFile()).use { z ->
        z.entries().asSequence().filter { !it.isDirectory }.associate { it.name to z.getInputStream(it).use { s -> s.readBytes() } }
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun noDuplicateEntriesAndNoSignatures() {
        for (jar in jars) ZipFile(jar.toFile()).use { z ->
            val names = z.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
            assertEquals(emptyList(), names.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.toList(), "duplicate zip entries in ${jar.fileName}")
            val signatures = names.filter { Regex("META-INF/.*\\.(SF|DSA|RSA|EC)").matches(it) }
            assertEquals(emptyList(), signatures, "signature files must be stripped in ${jar.fileName}")
        }
    }

    /** The bundled code font (JetBrains Mono, SIL OFL 1.1) travels with its licence text in every flavor. */
    @Test fun bundledCodeFontAndItsLicenceAreInside() {
        for (jar in jars) {
            val e = entries(jar)
            val dir = "com/formdev/flatlaf/fonts/jetbrains_mono/"
            for (face in listOf("Regular", "Bold", "Italic", "BoldItalic")) {
                val ttf = e["${dir}JetBrainsMono-$face.ttf"]
                assertTrue(ttf != null && ttf.size > 100_000, "JetBrains Mono $face missing from ${jar.fileName}")
                assertTrue(ttf.take(4) == listOf<Byte>(0, 1, 0, 0), "JetBrains Mono $face is not a TrueType file")
            }
            val ofl = e["${dir}OFL.txt"]?.toString(Charsets.UTF_8).orEmpty()
            assertTrue(ofl.contains("SIL OPEN FONT LICENSE Version 1.1") && ofl.contains("JetBrains Mono Project Authors"), "OFL licence text missing from ${jar.fileName}")
        }
    }

    // Third-party libraries that carry their own JNI libraries in their own resource folders (not ours, not executables):
    // FlatLaf (window decorations) and JNA (terminal detection via Clikt/Mordant). Anything else native outside native/ fails.
    private val thirdPartyNatives = listOf(
        Regex("com/formdev/flatlaf/natives/(lib)?flatlaf-[a-z0-9_-]+\\.(so|dll|dylib)"),
        Regex("com/sun/jna/[a-z0-9-]+/(lib)?jnidispatch\\.(so|dll|jnilib|a)"),
        // sqlite-jdbc (SQL requests): its engine as an in-process shared library per platform, extracted to a temp dir and loaded; never an executable.
        Regex("org/sqlite/native/[A-Za-z-]+/[a-z0-9_]+/(lib)?sqlitejdbc\\.(so|dll|dylib)"),
    )

    /** The core rule: our natives are only `native/<os>-<arch>/libqjs.<ext>` (+ sidecars/manifest); third-party natives only on the allowlist; every native file is a shared object. */
    @Test fun onlySharedLibrariesAndNoExecutables() {
        val allowed = Regex("native/(linux|macos|windows)-(x86_64|aarch64)/(libqjs\\.(so|dylib|dll))(\\.sha256)?")
        for (jar in jars) {
            val problems = mutableListOf<String>()
            for ((name, bytes) in entries(jar)) {
                val base = name.substringAfterLast('/').lowercase()
                if (base.endsWith(".exe") || base == "qjs" || base.endsWith(".bat") || base.endsWith(".cmd") || base.endsWith(".sh") || base.endsWith(".com")) {
                    problems += "forbidden executable/script: $name"; continue
                }
                if (name.startsWith("native/")) {
                    if (name == "native/manifest.json") continue
                    val m = allowed.matchEntire(name)
                    if (m == null) { problems += "unexpected file under native/: $name"; continue }
                    if (name.endsWith(".sha256")) continue
                    problems += formatMatchesExtension(name, bytes, m.groupValues[4]) + checkSharedObject(name, bytes, m.groupValues[4])
                } else if (thirdPartyNatives.any { it.matches(name) }) {
                    problems += checkSharedObject(name, bytes, name.substringAfterLast('.'))
                } else if (base.endsWith(".dll") || base.endsWith(".so") || base.endsWith(".dylib") || base.endsWith(".jnilib") || base.endsWith(".a") && hasNativeMagic(bytes) || Regex(".*\\.so\\.[0-9.]+").matches(base)) {
                    problems += "native library outside native/ and not on the third-party allowlist: $name"
                } else if (hasNativeMagic(bytes)) {
                    problems += "native binary content outside native/: $name"
                }
            }
            assertEquals(emptyList(), problems, "in ${jar.fileName}")
        }
    }

    private fun be32(b: ByteArray, off: Int) = ByteBuffer.wrap(b).order(ByteOrder.BIG_ENDIAN).getInt(off)
    private fun le32(b: ByteArray, off: Int) = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).getInt(off)
    private fun u16(b: ByteArray, off: Int, little: Boolean) =
        if (little) (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8) else ((b[off].toInt() and 0xff) shl 8) or (b[off + 1].toInt() and 0xff)

    private fun isElf(b: ByteArray) = b.size >= 20 && b[0] == 0x7F.toByte() && b[1] == 'E'.code.toByte() && b[2] == 'L'.code.toByte() && b[3] == 'F'.code.toByte()
    private fun isPe(b: ByteArray): Boolean {
        if (b.size < 0x44 || b[0] != 'M'.code.toByte() || b[1] != 'Z'.code.toByte()) return false
        val peOff = le32(b, 0x3C)
        return peOff in 0x40..(b.size - 24) && String(b, peOff, 4, Charsets.ISO_8859_1) == "PE\u0000\u0000"   // MZ stub AND a real PE header
    }
    private fun isMachO(b: ByteArray) = b.size >= 16 && be32(b, 0).let { it == 0xFEEDFACE.toInt() || it == 0xFEEDFACF.toInt() || it == 0xCEFAEDFE.toInt() || it == 0xCFFAEDFE.toInt() }
    private fun isArArchive(b: ByteArray) = b.size >= 8 && String(b, 0, 7, Charsets.ISO_8859_1) in listOf("!<arch>", "<bigaf>")

    /** AIX XCOFF object (JNA names its AIX shared objects `.a`): magic 0x01DF (32-bit) / 0x01F7 (64-bit). */
    private fun isXcoff(b: ByteArray) = b.size >= 20 && u16(b, 0, little = false).let { it == 0x01DF || it == 0x01F7 }

    private fun hasNativeMagic(b: ByteArray) = isElf(b) || isMachO(b) || isPe(b) || isArArchive(b) || isXcoff(b)

    /** ELF ET_DYN (either endianness), Mach-O MH_DYLIB/MH_BUNDLE, PE with IMAGE_FILE_DLL, or a static archive for `.a`: an executable of the same format fails these. */
    private fun checkSharedObject(name: String, b: ByteArray, ext: String): List<String> = when {
        isXcoff(b) -> if (u16(b, 18, little = false) and 0x2000 != 0) emptyList() else listOf("$name is an XCOFF file without the F_SHROBJ (shared object) flag")
        ext == "a" -> if (isArArchive(b)) emptyList() else listOf("$name is neither an ar archive nor an AIX shared object")
        isElf(b) -> if (u16(b, 16, little = b[5].toInt() == 1) == 3) emptyList() else listOf("$name is an ELF file but not ET_DYN (shared object)")
        isMachO(b) -> {
            val little = be32(b, 0) == 0xCEFAEDFE.toInt() || be32(b, 0) == 0xCFFAEDFE.toInt()
            val type = if (little) le32(b, 12) else be32(b, 12)
            if (type == 6 || type == 8 && ext == "jnilib") emptyList() else listOf("$name is a Mach-O file of type $type, not MH_DYLIB")
        }
        isPe(b) -> {
            val peOff = if (b.size > 0x40) le32(b, 0x3C) else -1
            when {
                peOff < 0 || peOff + 24 > b.size || String(b, peOff, 4, Charsets.ISO_8859_1) != "PE\u0000\u0000" -> listOf("$name has no PE signature")
                u16(b, peOff + 22, little = true) and 0x2000 == 0 -> listOf("$name is a PE executable, not a DLL")
                else -> emptyList()
            }
        }
        else -> listOf("$name is not a recognised shared-library format")
    }

    /** Per-extension sanity for OUR natives: the format must match the name (a .dll is a PE, a .so an ELF, a .dylib a Mach-O). */
    private fun formatMatchesExtension(name: String, b: ByteArray, ext: String): List<String> = when (ext) {
        "so" -> if (isElf(b)) emptyList() else listOf("$name is not an ELF file")
        "dylib" -> if (isMachO(b)) emptyList() else listOf("$name is not a Mach-O file")
        "dll" -> if (isPe(b)) emptyList() else listOf("$name is not a PE file")
        else -> listOf("$name: unknown library extension")
    }

    @Test fun nativesMatchTheFlavorAndTheirManifest() {
        for (jar in jars) {
            val e = entries(jar)
            val flavor = ZipFile(jar.toFile()).use { it.manifestAttribute("Lighthouse-Flavor") }
            val libs = e.keys.filter { it.startsWith("native/") && Regex(".*/libqjs\\.(so|dylib|dll)").matches(it) }
            val platforms = libs.map { it.removePrefix("native/").substringBefore('/') }.sorted()
            if (flavor == "all") assertTrue(platforms.size >= 1 || !TestJars.requireNatives, "universal jar has no natives: $platforms")
            else assertTrue(platforms.isEmpty() || platforms == listOf(flavor), "per-platform jar '$flavor' carries natives for $platforms")
            if (TestJars.requireNatives) {
                if (flavor == "all") assertEquals(6, platforms.size, "the QuickJS release zip provides six platforms; the universal jar has $platforms")
                else assertEquals(listOf(flavor), platforms, "jar for $flavor must carry exactly its own natives")
            }
            // native/manifest.json lists exactly what is inside, with the right digests, and the manifest attribute pins the manifest.
            val manifest = e["native/manifest.json"] ?: error("native/manifest.json missing in ${jar.fileName}")
            val text = manifest.toString(Charsets.UTF_8)
            val listed = Regex("\"platform\": \"([^\"]+)\", \"name\": \"([^\"]+)\", \"sha256\": \"([0-9a-f]{64})\", \"size\": (\\d+)").findAll(text).map {
                val (p, n, s, size) = it.destructured; listOf("native/$p/$n", s, size)
            }.toList()
            assertEquals(libs.sorted(), listed.map { it[0] }.sorted(), "manifest.json must list exactly the bundled libraries in ${jar.fileName}")
            for ((path, s, size) in listed) {
                assertEquals(s, sha(e.getValue(path)), "sha256 in manifest.json for $path")
                assertEquals(size.toLong(), e.getValue(path).size.toLong(), "size in manifest.json for $path")
                assertEquals(s, e.getValue("$path.sha256").toString(Charsets.UTF_8).trim(), "sidecar $path.sha256 must equal the manifest digest")
            }
            ZipFile(jar.toFile()).use { z -> assertEquals(sha(manifest), z.manifestAttribute("Lighthouse-Natives-Sha256")) }
        }
    }

    /** sqlite-jdbc's libraries: the universal jar carries every platform, a per-platform jar only its own. */
    @Test fun sqliteNativesFollowTheFlavor() {
        for (jar in jars) {
            val e = entries(jar)
            val flavor = ZipFile(jar.toFile()).use { it.manifestAttribute("Lighthouse-Flavor") }
            val libs = e.keys.filter { it.startsWith("org/sqlite/native/") && Regex(".*sqlitejdbc\\.(so|dll|dylib)").matches(it) }
            assertTrue(libs.isNotEmpty(), "no sqlite natives in ${jar.fileName}")
            val dirs = libs.map { it.removePrefix("org/sqlite/native/").substringBeforeLast('/') }.toSet()
            if (flavor == "all") assertTrue(setOf("Linux/x86_64", "Linux/aarch64", "Mac/x86_64", "Mac/aarch64", "Windows/x86_64", "Windows/aarch64").all { it in dirs }, "universal jar lacks sqlite natives: $dirs")
            else {
                val own = mapOf("linux-x86_64" to "Linux/x86_64", "linux-aarch64" to "Linux/aarch64", "macos-x86_64" to "Mac/x86_64", "macos-aarch64" to "Mac/aarch64", "windows-x86_64" to "Windows/x86_64", "windows-aarch64" to "Windows/aarch64").getValue(flavor!!)
                assertTrue(own in dirs && dirs.all { it == own || it == own.replace("Linux/", "Linux-Musl/") }, "per-platform jar '$flavor' carries sqlite natives for $dirs")
            }
        }
    }

    @Test fun theApplicationIconShipsInEveryJar() {
        for (jar in jars) {
            val e = entries(jar)
            for (size in listOf(16, 32, 48, 64, 128, 256, 512)) assertTrue("lh/app/icons/lighthouse-$size.png" in e, "icon $size px missing from ${jar.fileName}")
            for (variant in listOf("black", "white")) for (size in listOf(16, 24, 32, 256)) assertTrue("lh/app/icons/lighthouse-$variant-$size.png" in e, "$variant glyph $size px missing from ${jar.fileName}")
        }
    }

    @Test fun manifestAttributes() {
        for (jar in jars) ZipFile(jar.toFile()).use { z ->
            assertEquals("lh.dist.Launcher", z.manifestAttribute("Main-Class"))
            assertEquals("true", z.manifestAttribute("Multi-Release"))
            assertEquals("ALL-UNNAMED", z.manifestAttribute("Enable-Native-Access"))
            assertEquals(TestJars.version, z.manifestAttribute("Implementation-Version"), "Implementation-Version in ${jar.fileName}")
        }
    }

    @Test fun serviceFilesAreMergedNotOverwritten() {
        for (jar in jars) {
            val e = entries(jar)
            fun lines(service: String) = (e["META-INF/services/$service"] ?: error("$service missing in ${jar.fileName}")).toString(Charsets.UTF_8).lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            val engines = lines("lh.exec.ProtocolEngine")
            for (c in listOf("lh.graphql.GraphQlEngine", "lh.grpc.GrpcEngine", "lh.ws.WebSocketEngine", "lh.sse.SseEngine", "lh.net.NetEngine", "lh.http.HttpEngine")) assertTrue(c in engines, "$c missing from merged lh.exec.ProtocolEngine: $engines")
            // JDBC drivers (SQL requests): every bundled driver's registration must survive the merge, and the engine registration too.
            assertTrue("lh.sql.SqlEngine" in engines, "lh.sql.SqlEngine missing from merged lh.exec.ProtocolEngine: $engines")
            val drivers = lines("java.sql.Driver")
            for (d in listOf("org.postgresql.Driver", "org.sqlite.JDBC", "org.h2.Driver", "com.microsoft.sqlserver.jdbc.SQLServerDriver")) assertTrue(d in drivers, "$d missing from merged java.sql.Driver: $drivers")
            assertTrue(drivers.none { it.contains("mariadb", true) || it.contains("mysql", true) || it.contains("oracle", true) }, "only permissively licensed drivers are bundled: $drivers")
            assertTrue("io.grpc.okhttp.OkHttpChannelProvider" in lines("io.grpc.ManagedChannelProvider"))
            assertTrue("io.grpc.internal.DnsNameResolverProvider" in lines("io.grpc.NameResolverProvider"))
            assertTrue("io.grpc.internal.PickFirstLoadBalancerProvider" in lines("io.grpc.LoadBalancerProvider"))
            assertTrue("io.grpc.okhttp.OkHttpServerProvider" in lines("io.grpc.ServerProvider"))
            // Two jars each contribute their own provider: both must survive (a plain copy keeps only one).
            assertTrue(lines("io.grpc.LoadBalancerProvider").size >= 3, "grpc LoadBalancerProvider registrations from several jars must all be present")
        }
    }

    /** Duplicate policy (see verifyShadingConflicts): the Wire copies of the well-known protos must win; Wire's descriptor.proto is the newer one (~62 KB vs 50 KB). */
    @Test fun wireCopiesOfWellKnownProtosWin() {
        for (jar in jars) {
            val d = entries(jar)["google/protobuf/descriptor.proto"] ?: error("descriptor.proto missing in ${jar.fileName}")
            assertTrue(d.size > 55_000, "expected Wire's descriptor.proto (~62 KB), got ${d.size} bytes in ${jar.fileName}")
        }
    }

    @Test fun kotlinMetadataAndBouncyCastleSurvive() {
        for (jar in jars) {
            val names = ZipFile(jar.toFile()).use { z -> z.entries().asSequence().map { it.name }.toSet() }
            assertTrue(names.any { it.startsWith("META-INF/") && it.endsWith(".kotlin_module") }, "kotlin_module metadata missing")
            assertTrue("org/bouncycastle/jce/provider/BouncyCastleProvider.class" in names, "bcprov missing")
            assertFalse(names.any { it == "module-info.class" }, "module-info.class must be dropped")
        }
    }
}
