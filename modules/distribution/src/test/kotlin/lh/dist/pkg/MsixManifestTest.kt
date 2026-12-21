package lh.dist.pkg

import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.w3c.dom.Document
import org.w3c.dom.Element

/** The MSIX manifest and layout are generated on every OS; only makeappx needs Windows. These checks are structural (no schema offline). */
class MsixManifestTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "packaging/msix/AppxManifest.xml.in").isFile }
    private val template = File(root, "packaging/msix/AppxManifest.xml.in").readText()

    private fun parse(xml: String): Document = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(xml.byteInputStream())
    private fun Document.all(ns: String, name: String) = getElementsByTagNameNS(ns, name).let { l -> (0 until l.length).map { l.item(it) as Element } }
    private val foundation = "http://schemas.microsoft.com/appx/manifest/foundation/windows10"
    private val uap = "http://schemas.microsoft.com/appx/manifest/uap/windows10"

    @Test fun identityIsExactlyTheReservedOne() {
        val doc = parse(Msix.manifest(template, "0.1.0-alpha.16", "x64"))
        val id = doc.all(foundation, "Identity").single()
        assertEquals("K3D0.lighthouse-ce", id.getAttribute("Name"))
        assertEquals("CN=7F0CBC95-8035-4AF2-9B17-C38D58351CE5", id.getAttribute("Publisher"))
        assertEquals("1.1.116.0", id.getAttribute("Version"))
        assertEquals("x64", id.getAttribute("ProcessorArchitecture"))
        assertEquals("K3D0", doc.all(foundation, "PublisherDisplayName").single().textContent)
        assertEquals("lighthouse-ce", doc.all(foundation, "DisplayName").first().textContent)   // the name reserved in Partner Center
        assertEquals(Msix.IDENTITY_NAME, id.getAttribute("Name"))
        assertEquals(Msix.PUBLISHER, id.getAttribute("Publisher"))
        assertEquals("arm64", parse(Msix.manifest(template, "1.0.0", "arm64")).all(foundation, "Identity").single().getAttribute("ProcessorArchitecture"))
        assertEquals("K3D0.lighthouse-ce_tfmtd4yrk952g", Msix.PACKAGE_FAMILY_NAME)
    }

    @Test fun twoApplicationsDesktopAndCommandLineWithTheAlias() {
        val doc = parse(Msix.manifest(template, "0.1.0-alpha.16", "arm64"))
        val apps = doc.all(foundation, "Application")
        assertEquals(listOf("Lighthouse", "Lh"), apps.map { it.getAttribute("Id") })
        assertEquals(listOf("App\\lighthouse.exe", "App\\lh.exe"), apps.map { it.getAttribute("Executable") })
        assertTrue(apps.all { it.getAttribute("EntryPoint") == "Windows.FullTrustApplication" })
        val ids = apps.map { it.getAttribute("Id") }
        assertTrue(ids.all { Regex("[A-Za-z][A-Za-z0-9.]*").matches(it) }, "Application Id must be alphanumeric")
        val visual = doc.all(uap, "VisualElements")
        // No app may be "none" (headless): the Store rejects the package without the HeadlessAppBypass waiver.
        assertTrue(visual.none { it.getAttribute("AppListEntry") == "none" })
        val alias = doc.all("http://schemas.microsoft.com/appx/manifest/desktop/windows10", "ExecutionAlias").single()
        assertEquals("lh.exe", alias.getAttribute("Alias"))
        val ext = doc.all("http://schemas.microsoft.com/appx/manifest/uap/windows10/3", "Extension").single()
        assertEquals("windows.appExecutionAlias", ext.getAttribute("Category"))
        assertEquals("App\\lh.exe", ext.getAttribute("Executable"))
        val caps = doc.all(foundation, "Capability").map { it.getAttribute("Name") } +
            doc.all("http://schemas.microsoft.com/appx/manifest/foundation/windows10/restrictedcapabilities", "Capability").map { it.getAttribute("Name") }
        assertEquals(setOf("internetClient", "internetClientServer", "privateNetworkClientServer", "runFullTrust"), caps.toSet())
        assertEquals("10.0.17763.0", doc.all(foundation, "TargetDeviceFamily").single().getAttribute("MinVersion"))
    }

    @Test fun everyNamespacePrefixUsedIsDeclaredAndIgnorable() {
        val xml = Msix.manifest(template, "0.1.0", "x64")
        val doc = parse(xml)
        val ignorable = doc.documentElement.getAttribute("IgnorableNamespaces").split(' ')
        for (p in ignorable) assertTrue(doc.documentElement.hasAttribute("xmlns:$p"), "IgnorableNamespaces lists $p without declaring it")
        assertFalse(xml.contains("@"), "unfilled placeholder")
    }

    @Test fun layoutHasTheManifestTheAppImageAndEveryReferencedAsset() {
        val tmp = Files.createTempDirectory("msix-layout").toFile()
        try {
            val img = File(tmp, "image").also { File(it, "runtime").mkdirs(); File(it, "lighthouse.exe").writeText("x"); File(it, "lh.exe").writeText("x") }
            val out = File(tmp, "layout")
            Msix.layout(img, out, "0.1.0-alpha.16", "x64", File(root, "docs/assets"), template)
            assertTrue(File(out, "AppxManifest.xml").isFile)
            assertTrue(File(out, "App/lighthouse.exe").isFile && File(out, "App/lh.exe").isFile)
            val doc = parse(File(out, "AppxManifest.xml").readText())
            // every logo the manifest names must exist in at least one scale/target-size variant
            val refs = buildList {
                add(doc.all(foundation, "Logo").single().textContent)
                doc.all(uap, "VisualElements").forEach { add(it.getAttribute("Square150x150Logo")); add(it.getAttribute("Square44x44Logo")) }
                doc.all(uap, "DefaultTile").forEach { add(it.getAttribute("Wide310x150Logo")) }
            }
            for (ref in refs) {
                val stem = ref.removePrefix("Assets\\").removeSuffix(".png")
                val found = File(out, "Assets").listFiles().orEmpty().filter { it.name.startsWith("$stem.") }
                assertTrue(found.isNotEmpty(), "no asset variant for $ref")
            }
            for (a in Msix.assets()) {
                val png = ImageIO.read(File(out, "Assets/${a.name}")) ?: error("not a PNG: ${a.name}")
                assertEquals(a.w to a.h, png.width to png.height, a.name)
            }
            // the picture is not blank
            val big = ImageIO.read(File(out, "Assets/Square150x150Logo.scale-200.png"))
            assertTrue((0 until big.width).any { x -> (0 until big.height).any { y -> (big.getRGB(x, y) ushr 24) > 0 } })
        } finally { tmp.deleteRecursively() }
    }

    @Test fun appStreamTemplateFillsInVersionAndType() {
        val t = File(root, "packaging/appimage/io.github.alfu32.lighthouse.appdata.xml.in").readText()
        val doc = parse(Templates.appStream(t, "0.1.0-alpha.16", "2026-01-02"))
        val rel = doc.getElementsByTagName("release").item(0) as Element
        assertEquals("0.1.0-alpha.16", rel.getAttribute("version")); assertEquals("development", rel.getAttribute("type")); assertEquals("2026-01-02", rel.getAttribute("date"))
        assertEquals("stable", (parse(Templates.appStream(t, "1.0.0", "2026-01-02")).getElementsByTagName("release").item(0) as Element).getAttribute("type"))
        assertEquals("io.github.alfu32.lighthouse", doc.getElementsByTagName("id").item(0).textContent)
        // screenshots point at files that exist in the repository
        val urls = Regex("""main/(docs/releases/screenshots/[^<]+\.png)""").findAll(t).map { it.groupValues[1] }.toList()
        assertEquals(3, urls.size)
        for (u in urls) assertTrue(File(root, u).isFile, "screenshot missing: $u")
    }
}
