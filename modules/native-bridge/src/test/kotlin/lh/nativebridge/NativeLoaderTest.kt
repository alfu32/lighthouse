package lh.nativebridge

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private class FakeLoader(val files: Map<String, ByteArray>) : ClassLoader(null) {
    override fun getResourceAsStream(name: String): InputStream? = files[name]?.let { ByteArrayInputStream(it) }
    override fun getResource(name: String): URL? = if (files.containsKey(name)) URL("file:/fake/$name") else null
}

class NativeLoaderTest {
    private val key = PlatformKey("linux", "x86_64")
    private val bytes = "not a real library".toByteArray()
    private val sha = NativeLoader.sha256Hex(bytes)

    private fun loader(dirs: List<Path>, extra: Map<String, ByteArray> = emptyMap()) =
        NativeLoader(FakeLoader(mapOf("native/linux-x86_64/libfake.so" to bytes) + extra), dirs, key)

    @Test fun platformKeyParsingAndNames() {
        assertEquals(PlatformKey("windows", "aarch64"), PlatformKey.parse("windows-aarch64"))
        assertEquals("libqjs.dll", PlatformKey("windows", "x86_64").libraryFileName("qjs"))
        assertEquals("libqjs.dylib", PlatformKey("macos", "aarch64").libraryFileName("qjs"))
        assertEquals("libqjs.so", key.libraryFileName("qjs"))
        assertFailsWith<IllegalArgumentException> { PlatformKey.parse("nonsense") }
    }

    @Test fun extractsToContentAddressedDirAndReuses() {
        val dir = Files.createTempDirectory("lh-nl")
        val l = loader(listOf(dir))
        val first = l.extract("libfake.so")
        assertEquals(dir.resolve(sha).resolve("libfake.so"), first.path)
        assertFalse(first.reused)
        assertEquals(sha, NativeLoader.sha256Hex(Files.readAllBytes(first.path)))
        val second = l.extract("libfake.so")
        assertTrue(second.reused)
    }

    @Test fun repairsCorruptedCacheFile() {
        val dir = Files.createTempDirectory("lh-nl")
        val l = loader(listOf(dir))
        val p = l.extract("libfake.so").path
        Files.write(p, "tampered".toByteArray())
        val again = l.extract("libfake.so")
        assertFalse(again.reused)
        assertEquals(sha, NativeLoader.sha256Hex(Files.readAllBytes(again.path)))
    }

    @Test fun sidecarMismatchIsRejected() {
        val dir = Files.createTempDirectory("lh-nl")
        val l = loader(listOf(dir), mapOf("native/linux-x86_64/libfake.so.sha256" to "00".repeat(32).toByteArray()))
        val e = assertFailsWith<NativeLoadException> { l.extract("libfake.so") }
        assertTrue(e.message!!.contains("integrity"))
    }

    @Test fun matchingSidecarAccepted() {
        val dir = Files.createTempDirectory("lh-nl")
        val l = loader(listOf(dir), mapOf("native/linux-x86_64/libfake.so.sha256" to sha.toByteArray()))
        assertEquals(sha, l.extract("libfake.so").sha256)
    }

    @Test fun fallsBackWhenFirstDirUnusable() {
        val base = Files.createTempDirectory("lh-nl")
        val blocker = Files.createFile(base.resolve("iam-a-file"))
        val good = base.resolve("good")
        val ex = loader(listOf(blocker.resolve("sub"), good)).extract("libfake.so")
        assertEquals(good, ex.cacheDir)
    }

    @Test fun missingResourceGivesClearError() {
        val e = assertFailsWith<NativeLoadException> { loader(listOf(Files.createTempDirectory("x"))).extract("libnope.so") }
        assertTrue(e.message!!.contains("not bundled for platform linux-x86_64"))
    }

    @Test fun loadFailureListsAllAttempts() {
        val d1 = Files.createTempDirectory("lh-a"); val d2 = Files.createTempDirectory("lh-b")
        val e = assertFailsWith<NativeLoadException> { loader(listOf(d1, d2)).load("libfake.so") } // bytes are not an ELF
        assertTrue(e.message!!.contains(d1.toString()) && e.message!!.contains(d2.toString()), e.message)
    }

    @Test fun concurrentExtractionIsSafe() {
        val dir = Files.createTempDirectory("lh-nl")
        val pool = Executors.newFixedThreadPool(8)
        val results = (1..16).map { pool.submit<ExtractedLibrary> { loader(listOf(dir)).extract("libfake.so") } }.map { it.get(20, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals(1, results.map { it.path }.toSet().size)
        assertTrue(results.count { !it.reused } >= 1)
        assertEquals(sha, NativeLoader.sha256Hex(Files.readAllBytes(results.first().path)))
    }

    @Test fun doctorReportsMissingLibrary() {
        val r = NativeDoctor.run(loader(listOf(Files.createTempDirectory("x"))), listOf("libnope.so"))
        assertFalse(r.ok)
        assertTrue(r.render().contains("FAIL") && r.render().contains("libnope.so"))
        assertNotEquals(0, r.checks.size)
    }

    @Test fun defaultCacheDirsHonorsSystemProperty() {
        System.setProperty("lh.native.dir", "/tmp/lh-explicit")
        try {
            assertEquals(java.nio.file.Path.of("/tmp/lh-explicit").toString(), NativeLoader.defaultCacheDirs().first().toString())
        } finally { System.clearProperty("lh.native.dir") }
    }

    @Test fun unsupportedPlatformMessagePointsToTheUniversalJar() {
        val manifest = """{"schema":1,"flavor":"linux-x86_64","libraries":[{"platform":"linux-x86_64","name":"libqjs.so","sha256":"x","size":1}]}"""
        val l = NativeLoader(FakeLoader(mapOf("native/manifest.json" to manifest.toByteArray())), emptyList(), PlatformKey("macos", "aarch64"))
        assertEquals(listOf("linux-x86_64"), l.bundledPlatforms())
        val e = assertFailsWith<NativeLoadException> { l.bundled("libqjs.dylib") }
        assertTrue(e.message!!.contains("not bundled for platform macos-aarch64"), e.message)
        assertTrue(e.message!!.contains("bundles natives for: linux-x86_64") && e.message!!.contains("universal lighthouse-<version>-all.jar"), e.message)
    }

    @Test fun noManifestMeansNoPlatformList() {
        val l = NativeLoader(FakeLoader(emptyMap()), emptyList(), key)
        assertEquals(emptyList(), l.bundledPlatforms())
        assertFalse(l.unsupportedPlatformHint().contains("bundles natives for"))
    }
}
