package lh.storage

import lh.model.*
import lh.vars.Scope
import kotlin.test.*

class InheritanceTest {
    private val repo = CollectionRepository()

    private fun fixture(): Pair<java.nio.file.Path, LoadedCollection> {
        val root = tempDir(); repo.create(root, "c")
        repo.saveConfig(root, CollectionConfig(
            name = "c", baseUrl = "https://api.test",
            auth = AuthSpec.Bearer("{{coll}}"),
            headers = listOf(KeyValue("X-Coll", "1"), KeyValue("Accept", "text/plain"), KeyValue("X-Remove", "me")),
            vars = listOf(KeyValue("v", "coll"), KeyValue("only-coll", "c")),
            scripts = Scripts(pre = "C-pre", post = "C-post", tests = "C-test"),
        ))
        repo.createFolder(root, "f", FolderMeta(
            auth = AuthSpec.Basic("u", "p"),
            headers = listOf(KeyValue("Accept", "application/json"), KeyValue("X-Folder", "1")),
            vars = listOf(KeyValue("v", "folder")),
            scripts = Scripts(pre = "F-pre", post = "F-post"),
        ))
        repo.createFolder(root, "f/g", FolderMeta(
            headers = listOf(KeyValue("X-Remove", "", enabled = false)),
            vars = listOf(KeyValue("v", "inner")),
            scripts = Scripts(pre = "G-pre", tests = "G-test"),
        ))
        repo.saveRequest(root, "f/g/r.req.yaml", Request(
            name = "r", vars = listOf(KeyValue("v", "req")),
            http = HttpSpec(url = "users/{{id}}", headers = listOf(KeyValue("X-Req", "1"), KeyValue("accept", "application/xml"))),
            scripts = Scripts(pre = "R-pre", post = "R-post", tests = "R-test"),
        ))
        repo.saveRequest(root, "top.req.yaml", httpRequest("top", url = "http://abs/x"))
        return root to repo.load(root)
    }

    @Test fun authIsNearestExplicitOutward() {
        val (_, c) = fixture()
        val inner = Inheritance.resolve(c, "f/g/r.req.yaml")
        assertEquals(AuthSpec.Basic("u", "p"), inner.auth); assertEquals("f", inner.authOrigin)
        val top = Inheritance.resolve(c, "top.req.yaml")
        assertEquals(AuthSpec.Bearer("{{coll}}"), top.auth); assertEquals("collection", top.authOrigin)
    }

    @Test fun requestAuthOverridesAndNoAuthStops() {
        val (root, _) = fixture()
        repo.saveRequest(root, "f/g/own.req.yaml", Request(name = "own", auth = AuthSpec.ApiKey("k", "v"), http = HttpSpec(url = "u")))
        repo.saveRequest(root, "f/g/none.req.yaml", Request(name = "none", auth = AuthSpec.NoAuth, http = HttpSpec(url = "u")))
        val c = repo.load(root)
        assertEquals("request", Inheritance.resolve(c, "f/g/own.req.yaml").authOrigin)
        assertEquals(AuthSpec.NoAuth, Inheritance.resolve(c, "f/g/none.req.yaml").auth)
    }

    @Test fun nothingConfiguredResolvesToNoAuth() {
        val root = tempDir(); repo.create(root, "c"); repo.createRequest(root, "", httpRequest("a"))
        val e = Inheritance.resolve(repo.load(root), "a.req.yaml")
        assertEquals(AuthSpec.NoAuth, e.auth); assertEquals("none", e.authOrigin)
    }

    @Test fun headersMergeCaseInsensitivelyAndDisabledRemoves() {
        val (_, c) = fixture()
        val e = Inheritance.resolve(c, "f/g/r.req.yaml")
        assertEquals(listOf("X-Coll", "Accept", "X-Folder"), e.inheritedHeaders.map { it.key })
        assertEquals("application/json", e.inheritedHeaders.first { it.key == "Accept" }.value)
        assertEquals(setOf("X-Coll", "X-Folder", "X-Req", "accept"), e.headers.map { it.key }.toSet(), "own 'accept' replaces inherited 'Accept'")
        assertEquals("application/xml", e.headers.first { it.key.equals("accept", true) }.value)
        assertTrue(e.headers.none { it.key == "X-Remove" })
    }

    @Test fun scriptOrderPreOuterToInnerPostInnerToOuter() {
        val (_, c) = fixture()
        val e = Inheritance.resolve(c, "f/g/r.req.yaml")
        assertEquals(listOf("C-pre", "F-pre", "G-pre", "R-pre"), e.preScripts.map { it.code })
        assertEquals(listOf("R-post", "F-post", "C-post"), e.postScripts.map { it.code })
        assertEquals(listOf("R-test", "G-test", "C-test"), e.testScripts.map { it.code })
        assertEquals(listOf("collection", "f", "f/g", "request"), e.preScripts.map { it.origin })
    }

    @Test fun baseUrlAppliesToRelativeUrlsOnly() {
        val (_, c) = fixture()
        assertEquals("https://api.test/users/{{id}}", Inheritance.resolve(c, "f/g/r.req.yaml").url)
        assertEquals("http://abs/x", Inheritance.resolve(c, "top.req.yaml").url)
        val root = tempDir(); repo.create(root, "c")
        repo.saveRequest(root, "v.req.yaml", httpRequest("v", url = "{{baseUrl}}/p"))
        repo.saveConfig(root, CollectionConfig(name = "c", baseUrl = "https://b"))
        assertEquals("{{baseUrl}}/p", Inheritance.resolve(repo.load(root), "v.req.yaml").url)
    }

    @Test fun variableContextAppliesScopePrecedence() {
        val (_, c) = fixture()
        val e = Inheritance.resolve(c, "f/g/r.req.yaml")
        val env = Environment("dev", listOf(KeyValue("v", "env"), KeyValue("only-env", "e")))
        val ctx = e.variableContext(env, globals = mapOf("v" to "global", "only-global" to "g"))
        assertEquals("req", ctx.interpolate("{{v}}").text, "request > folder > environment > collection > global")
        assertEquals(Scope.REQUEST, ctx.resolve("v")!!.scope)
        assertEquals("c|e|g", ctx.interpolate("{{only-coll}}|{{only-env}}|{{only-global}}").text)
        ctx.set(Scope.RUNTIME, "v", "runtime"); assertEquals("runtime", ctx.interpolate("{{v}}").text)
        ctx.set(Scope.ITERATION_DATA, "v", "row"); assertEquals("row", ctx.interpolate("{{v}}").text)
        // folder beats environment when request has none
        val e2 = Inheritance.resolve(c, "top.req.yaml").variableContext(env)
        assertEquals("env", e2.interpolate("{{v}}").text)
    }
}
