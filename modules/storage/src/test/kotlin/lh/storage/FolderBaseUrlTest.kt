package lh.storage

import lh.model.*
import kotlin.test.*

/** Collection baseUrl + folder `baseUrl` fragments (outermost first) + the request's relative URL. */
class FolderBaseUrlTest {
    private val repo = CollectionRepository()

    @Test fun joinsWithExactlyOneSlash() {
        assertEquals("https://a/b/c", BaseUrls.join("https://a/b", "c"))
        assertEquals("https://a/b/c", BaseUrls.join("https://a/b/", "/c"))
        assertEquals("https://a/b/c", BaseUrls.join("https://a/b///", "///c"))
        assertEquals("https://a/b/", BaseUrls.join("https://a/b", ""))
    }

    @Test fun composeFoldsOuterToInnerAndSkipsBlanks() {
        assertEquals("https://a/v1/orders/eu", BaseUrls.compose(listOf("https://a/v1/", null, "/orders", "  ", "eu/")).let { it?.trimEnd('/') })
        assertNull(BaseUrls.compose(listOf(null, "", " ")))
        assertEquals("/v2", BaseUrls.compose(listOf(null, "/v2")))
    }

    @Test fun absoluteFragmentReplacesEverythingBeforeIt() {
        assertEquals("https://other.test/x/y", BaseUrls.compose(listOf("https://a/v1", "orders", "https://other.test/x", "y")))
        // a leading {{var}} may hold a whole URL and variables expand after composition: it counts as absolute
        assertEquals("{{host}}/api/z", BaseUrls.compose(listOf("https://a/v1", "orders", "{{host}}/api", "z")))
    }

    @Test fun queryAndFragmentInABaseAreReported() {
        assertNotNull(BaseUrls.problem("https://a/v1?x=1"))
        assertNotNull(BaseUrls.problem("/v1#top"))
        assertNull(BaseUrls.problem("https://a/{{ver}}/x"))
        assertNull(BaseUrls.problem(null))
    }

    private fun fixture(collectionBase: String? = "https://api.test/v1"): Pair<java.nio.file.Path, LoadedCollection> {
        val root = tempDir(); repo.create(root, "c")
        repo.saveConfig(root, CollectionConfig(name = "c", baseUrl = collectionBase))
        repo.createFolder(root, "orders", FolderMeta(baseUrl = "/orders/"))
        repo.createFolder(root, "orders/eu", FolderMeta(baseUrl = "eu/{{region}}"))
        repo.createFolder(root, "plain", FolderMeta())
        repo.saveRequest(root, "orders/eu/list.req.yaml", httpRequest("list", url = "items"))
        repo.saveRequest(root, "orders/one.req.yaml", httpRequest("one", url = "/one"))
        repo.saveRequest(root, "orders/abs.req.yaml", httpRequest("abs", url = "http://elsewhere/x"))
        repo.saveRequest(root, "orders/var.req.yaml", httpRequest("var", url = "{{host}}/x"))
        repo.saveRequest(root, "plain/p.req.yaml", httpRequest("p", url = "p"))
        repo.saveRequest(root, "top.req.yaml", httpRequest("top", url = "top"))
        return root to repo.load(root)
    }

    @Test fun effectiveUrlsComposeAcrossNestedFolders() {
        val (_, c) = fixture()
        assertEquals("https://api.test/v1/orders/eu/{{region}}/items", Inheritance.resolve(c, "orders/eu/list.req.yaml").url)
        assertEquals("https://api.test/v1/orders/one", Inheritance.resolve(c, "orders/one.req.yaml").url)
        assertEquals("https://api.test/v1/p", Inheritance.resolve(c, "plain/p.req.yaml").url)
        assertEquals("https://api.test/v1/top", Inheritance.resolve(c, "top.req.yaml").url)
    }

    @Test fun absoluteRequestUrlsIgnoreAllBases() {
        val (_, c) = fixture()
        assertEquals("http://elsewhere/x", Inheritance.resolve(c, "orders/abs.req.yaml").url)
        assertEquals("{{host}}/x", Inheritance.resolve(c, "orders/var.req.yaml").url)
    }

    @Test fun folderFragmentWithoutACollectionBase() {
        val (_, c) = fixture(collectionBase = null)
        assertEquals("/orders/one", Inheritance.resolve(c, "orders/one.req.yaml").url.let { it })
        assertEquals("p", Inheritance.resolve(c, "plain/p.req.yaml").url)
    }

    @Test fun variablesInFragmentsResolveWithTheNormalScopeRules() {
        val (_, c) = fixture()
        val eff = Inheritance.resolve(c, "orders/eu/list.req.yaml")
        val ctx = eff.variableContext(environment = Environment("e", listOf(KeyValue("region", "emea")))).freeze()
        assertEquals("https://api.test/v1/orders/eu/emea/items", ctx.interpolate(eff.url).text)
    }

    @Test fun otherUrlProtocolsUseTheComposedBaseToo() {
        val (root, _) = fixture()
        repo.saveRequest(root, "orders/g.req.yaml", Request(name = "g", protocol = "graphql", graphql = GraphQlSpec(url = "graphql", query = "{a}")))
        repo.saveRequest(root, "orders/s.req.yaml", Request(name = "s", protocol = "sse", sse = SseSpec(url = "events")))
        val c = repo.load(root)
        assertEquals("https://api.test/v1/orders/graphql", Inheritance.resolve(c, "orders/g.req.yaml").url)
        assertEquals("https://api.test/v1/orders/events", Inheritance.resolve(c, "orders/s.req.yaml").url)
    }

    @Test fun yamlRoundTripAndUnchangedFilesWithoutTheField() {
        val root = tempDir(); repo.create(root, "c")
        repo.createFolder(root, "a", FolderMeta(baseUrl = "/v2/orders"))
        repo.createFolder(root, "b", FolderMeta(name = "b"))
        assertEquals("/v2/orders", repo.loadFolderMeta(root, "a").baseUrl)
        assertTrue(java.nio.file.Files.readString(root.resolve("a/_folder.yaml")).contains("baseUrl: /v2/orders"))
        val before = java.nio.file.Files.readString(root.resolve("b/_folder.yaml"))
        assertFalse(before.contains("baseUrl"))
        repo.saveFolderMeta(root, "b", repo.loadFolderMeta(root, "b"))
        assertEquals(before, java.nio.file.Files.readString(root.resolve("b/_folder.yaml")))
        repo.saveFolderMeta(root, "a", repo.loadFolderMeta(root, "a").copy(baseUrl = null))
        assertFalse(java.nio.file.Files.readString(root.resolve("a/_folder.yaml")).contains("baseUrl"))
    }

    @Test fun queryInAFolderFragmentIsADiagnostic() {
        val root = tempDir(); repo.create(root, "c")
        repo.createFolder(root, "a", FolderMeta(baseUrl = "/v2?x=1"))
        val diags = repo.load(root).diagnostics
        assertTrue(diags.any { it.path == "a/_folder.yaml" && "query string" in it.message }, diags.toString())
    }
}
