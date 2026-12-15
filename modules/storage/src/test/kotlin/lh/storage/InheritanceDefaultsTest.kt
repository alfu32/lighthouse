package lh.storage

import lh.model.*
import lh.vars.Scope
import kotlin.test.*

/** Collection- and folder-level defaults: body, query, headers, vars, scripts, auth, with origin tracking (FR-WS-05). */
class InheritanceDefaultsTest {
    private val repo = CollectionRepository()
    private val collBody = Body.Text("application/json", """{"level":"collection"}""")
    private val folderBody = Body.Text("application/json", """{"level":"folder"}""")
    private val innerBody = Body.Text("text/plain", "inner")

    private fun fixture(): Pair<java.nio.file.Path, LoadedCollection> {
        val root = tempDir(); repo.create(root, "c")
        repo.saveConfig(root, CollectionConfig(
            name = "c", baseUrl = "https://api.test", body = collBody,
            headers = listOf(KeyValue("X-A", "coll"), KeyValue("X-B", "coll")),
            query = listOf(KeyValue("api-version", "1"), KeyValue("trace", "c"), KeyValue("drop", "x")),
            vars = listOf(KeyValue("v", "coll"), KeyValue("only-coll", "c"), KeyValue("off", "x", enabled = false)),
        ))
        repo.createFolder(root, "f", FolderMeta(
            body = folderBody, headers = listOf(KeyValue("x-a", "folder")),
            query = listOf(KeyValue("trace", "f"), KeyValue("drop", "", enabled = false)),
            vars = listOf(KeyValue("v", "folder")),
        ))
        repo.createFolder(root, "f/g", FolderMeta(vars = listOf(KeyValue("v", "inner"))))
        repo.createFolder(root, "h", FolderMeta(body = Body.None))
        return root to repo.load(root)
    }

    private fun httpIn(root: java.nio.file.Path, path: String, inherit: Boolean, body: Body = Body.None, query: List<KeyValue> = emptyList(), vars: List<KeyValue> = emptyList(), headers: List<KeyValue> = emptyList()): Pair<LoadedCollection, String> {
        repo.saveRequest(root, path, Request(name = "r", vars = vars, http = HttpSpec(url = "x", body = body, inheritBody = inherit, query = query, headers = headers)))
        return repo.load(root) to path
    }

    @Test fun bodyNearestFolderWinsOverCollectionAndOptInIsRequired() {
        val (root, _) = fixture()
        val (c1, p1) = httpIn(root, "f/g/a.req.yaml", inherit = true)
        val e1 = Inheritance.resolve(c1, p1)
        assertEquals(folderBody, e1.body); assertEquals("f", e1.bodyOrigin)
        assertEquals(folderBody, e1.defaultBody); assertEquals("f", e1.defaultBodyOrigin)

        val (c2, p2) = httpIn(root, "top.req.yaml", inherit = true)
        assertEquals(collBody, Inheritance.resolve(c2, p2).body); assertEquals("collection", Inheritance.resolve(c2, p2).bodyOrigin)

        val (c3, p3) = httpIn(root, "f/g/b.req.yaml", inherit = false)
        val e3 = Inheritance.resolve(c3, p3)
        assertEquals(Body.None, e3.body); assertEquals("none", e3.bodyOrigin)
        assertEquals(folderBody, e3.defaultBody, "UI still shows what opting in would give")
    }

    @Test fun requestBodyAndExplicitNoneStopInheritance() {
        val (root, _) = fixture()
        val (c1, p1) = httpIn(root, "f/own.req.yaml", inherit = true, body = innerBody)
        val e1 = Inheritance.resolve(c1, p1)
        assertEquals(innerBody, e1.body); assertEquals("request", e1.bodyOrigin)
        // folder `h` declares Body.None explicitly: it hides the collection default
        val (c2, p2) = httpIn(root, "h/r.req.yaml", inherit = true)
        val e2 = Inheritance.resolve(c2, p2)
        assertEquals(Body.None, e2.body); assertEquals(Body.None, e2.defaultBody); assertEquals("h", e2.defaultBodyOrigin)
    }

    @Test fun queryMergesOuterToInnerAndRequestWinsByName() {
        val (root, _) = fixture()
        val (c, p) = httpIn(root, "f/g/q.req.yaml", inherit = false, query = listOf(KeyValue("api-version", "2"), KeyValue("tag", "a"), KeyValue("tag", "b")))
        val e = Inheritance.resolve(c, p)
        // drop removed by folder, trace overridden by folder, api-version replaced by request
        assertEquals(listOf("trace=f"), e.inheritedQuery.filter { it.key != "api-version" }.map { "${it.key}=${it.value}" })
        assertEquals(listOf("trace=f", "api-version=2", "tag=a", "tag=b"), e.query.map { "${it.key}=${it.value}" })
        assertEquals(listOf("f", "request", "request", "request"), e.sourcedQuery.map { it.origin })
    }

    @Test fun disabledOwnQueryEntryRemovesInheritedOne() {
        val (root, _) = fixture()
        val (c, p) = httpIn(root, "f/q2.req.yaml", inherit = false, query = listOf(KeyValue("trace", "", enabled = false)))
        val e = Inheritance.resolve(c, p)
        assertTrue(e.query.none { it.key == "trace" && it.enabled })
        assertTrue(e.sourcedQuery.none { it.value.key == "trace" })
    }

    @Test fun headersTrackOriginPerLevel() {
        val (root, _) = fixture()
        val (c, p) = httpIn(root, "f/g/h.req.yaml", inherit = false, headers = listOf(KeyValue("X-C", "req"), KeyValue("X-B", "", enabled = false)))
        val e = Inheritance.resolve(c, p)
        val byKey = e.sourcedHeaders.associate { it.value.key.lowercase() to (it.value.value to it.origin) }
        assertEquals("folder" to "f", byKey["x-a"], "folder 'x-a' replaces collection 'X-A' case-insensitively")
        assertEquals("req" to "request", byKey["x-c"])
        assertNull(byKey["x-b"], "request's disabled row removes the inherited header")
        assertEquals(e.headers.map { it.key }, e.sourcedHeaders.map { it.value.key })
    }

    @Test fun varsPrecedenceAndOrigin() {
        val (root, _) = fixture()
        val (c, p) = httpIn(root, "f/g/v.req.yaml", inherit = false, vars = listOf(KeyValue("r", "1")))
        val e = Inheritance.resolve(c, p)
        val m = e.sourcedVars.associate { it.value.key to (it.value.value to it.origin) }
        assertEquals("inner" to "f/g", m["v"])
        assertEquals("c" to "collection", m["only-coll"])
        assertEquals("1" to "request", m["r"])
        assertNull(m["off"], "disabled variables never apply")
        assertEquals("inner", e.variableContext().interpolate("{{v}}").text)
        assertEquals(Scope.FOLDER, e.variableContext().resolve("v")!!.scope)
    }

    @Test fun otherProtocolsInheritHeadersAndBaseUrl() {
        val (root, _) = fixture()
        val gql = Request(name = "g", protocol = "graphql", graphql = GraphQlSpec(url = "graphql", headers = listOf(KeyValue("X-G", "own"))))
        val grpc = Request(name = "r", protocol = "grpc", grpc = GrpcSpec(target = "localhost:50051", metadata = listOf(KeyValue("x-m", "own"))))
        val ws = Request(name = "w", protocol = "websocket", websocket = WebSocketSpec(url = "ws://h/x"))
        val sse = Request(name = "s", protocol = "sse", sse = SseSpec(url = "events"))
        val net = Request(name = "n", protocol = "net", net = NetSpec(host = "127.0.0.1", port = 7))
        listOf("g" to gql, "r" to grpc, "w" to ws, "s" to sse, "n" to net).forEach { (n, r) -> repo.saveRequest(root, "f/$n.req.yaml", r) }
        val c = repo.load(root)
        fun eff(n: String) = Inheritance.resolve(c, "f/$n.req.yaml")
        assertEquals(listOf("X-G", "X-B", "x-a").sorted(), eff("g").headers.map { it.key }.sorted())
        assertEquals("https://api.test/graphql", eff("g").url)
        assertTrue(eff("r").headers.any { it.key == "x-m" } && eff("r").headers.any { it.key == "x-a" }, "gRPC metadata merges like headers")
        assertEquals("localhost:50051", eff("r").url, "gRPC targets are never prefixed with the base URL")
        assertEquals("ws://h/x", eff("w").url)
        assertEquals("https://api.test/events", eff("s").url)
        assertEquals("127.0.0.1:7", eff("n").url)
        assertEquals(Body.None, eff("g").body, "body inheritance is HTTP-only")
    }

    @Test fun protocolAdapterWritesWireBackIntoTheRightSpec() {
        val kv = listOf(KeyValue("a", "b"))
        val g = ProtocolInheritance.withWire(Request(name = "g", protocol = "graphql", graphql = GraphQlSpec(url = "u", query = "{q}")), "U", kv)
        assertEquals("U", g.graphql!!.url); assertEquals(kv, g.graphql!!.headers); assertEquals("{q}", g.graphql!!.query)
        val r = ProtocolInheritance.withWire(Request(name = "r", protocol = "grpc", grpc = GrpcSpec(target = "t")), "T2", kv)
        assertEquals("T2", r.grpc!!.target); assertEquals(kv, r.grpc!!.metadata)
        val n = Request(name = "n", protocol = "net", net = NetSpec(host = "h", port = 1))
        assertSame(n, ProtocolInheritance.withWire(n, "x", kv))
        assertFalse(ProtocolInheritance.supportsHeaders("net"))
    }

    @Test fun newLevelsRoundTripThroughYaml() {
        val (root, c) = fixture()
        assertEquals(collBody, c.config.body)
        assertEquals(listOf("api-version", "trace", "drop"), c.config.query.map { it.key })
        val folder = c.folderChain("f/g/x.req.yaml").first { it.path == "f" }
        assertEquals(folderBody, folder.meta.body)
        assertEquals("trace", folder.meta.query.first().key)
        assertEquals(Body.None, c.folderChain("h/x.req.yaml").first().meta.body, "explicit Body.None survives a round trip")
        // the files stay plain YAML a human can edit
        val yaml = java.nio.file.Files.readString(root.resolve("f/_folder.yaml"))
        assertTrue("body:" in yaml && "query:" in yaml, yaml)
    }

    @Test fun scriptOrderIsKeptAcrossFolderAndCollection() {
        val root = tempDir(); repo.create(root, "c")
        repo.saveConfig(root, CollectionConfig(name = "c", scripts = Scripts(pre = "c1", post = "c2", tests = "c3")))
        repo.createFolder(root, "a", FolderMeta(scripts = Scripts(pre = "a1", post = "a2", tests = "a3")))
        repo.createFolder(root, "a/b", FolderMeta(scripts = Scripts(pre = "b1", post = "b2", tests = "b3")))
        repo.saveRequest(root, "a/b/r.req.yaml", Request(name = "r", http = HttpSpec(url = "u"), scripts = Scripts(pre = "r1", post = "r2", tests = "r3")))
        val e = Inheritance.resolve(repo.load(root), "a/b/r.req.yaml")
        assertEquals(listOf("c1", "a1", "b1", "r1"), e.preScripts.map { it.code })
        assertEquals(listOf("r2", "b2", "a2", "c2"), e.postScripts.map { it.code })
        assertEquals(listOf("r3", "b3", "a3", "c3"), e.testScripts.map { it.code })
    }
}
