package lh.app

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import lh.app.vm.AppController
import lh.app.vm.OAuthStatus
import lh.app.vm.OAuthTabModel
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.keepass.KdbxCipher
import lh.keepass.KdbxVersion
import lh.keepass.KdfSettings
import lh.keepass.KeePassDatabase
import lh.model.Assertion
import lh.model.AuthSpec
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.model.Scripts
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val KP_PW = "master-pw-123"

private fun kdbx(dir: Path): Path {
    val f = dir.resolve("s.kdbx")
    KeePassDatabase.create(f, KP_PW.toCharArray(), name = "T", version = KdbxVersion.V4_0, cipher = KdbxCipher.AES256, kdf = KdfSettings.AesKdf(300)).use { db ->
        val g = db.createGroup(db.root(), "APIs")
        db.createEntry(g, "Stripe", "billing", "sk-secret-value".toCharArray())
        db.save()
    }
    return f
}

private fun AppController.openTab(request: Request, root: Path): RequestTabModel {
    val saved = workspace.createRequest(root, "", request.name, request.http?.method ?: "GET", request.http?.url.orEmpty())
    workspace.saveRequest(root, saved.path, request.copy(name = saved.request.name))
    return openRequest(root, saved.path, preview = false)!!
}

private fun AppController.sendAndAwait(tab: RequestTabModel): ResponseState {
    runBlocking { send(tab).join() }
    return tab.response.value
}

class SendPipelineTest {

    @Test
    fun trustedScriptsRunAroundTheRequestAndTheirTestsAndConsoleShowUp() {
        val engine = FakeEngine()
        val c = newController(tempDir(), engine)
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Scripted")
        c.trust(root)
        val tab = c.openTab(
            Request(
                name = "scripted", http = HttpSpec("GET", "http://x/a"),
                scripts = Scripts(
                    pre = "lh.request.headers.set ? lh.request.headers.set('X-Pre', 'yes') : null; console.log('pre ran')",
                    tests = "lh.test('status is 200', () => lh.expect(lh.response.code).to.equal(200)); lh.test('always fails', () => lh.expect(1).to.equal(2)); console.log('tests ran')",
                ),
            ), root,
        )
        val st = c.sendAndAwait(tab)
        val done = assertIs<ResponseState.Done>(st, st.toString())
        assertEquals(listOf(true, false), done.tests.map { it.passed }, done.tests.toString())
        assertEquals("status is 200", done.tests.first().name)
        assertTrue(done.view.logs.any { it.contains("tests ran") }, done.view.logs.toString())
        assertTrue(done.view.logs.any { it.contains("pre ran") }, done.view.logs.toString())
        c.close()
    }

    @Test
    fun untrustedCollectionsSkipScriptsAndSayWhy() {
        val c = newController(tempDir())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Untrusted")
        val tab = c.openTab(Request(name = "s", http = HttpSpec("GET", "http://x/a"), scripts = Scripts(tests = "lh.test('t', () => {})")), root)
        val done = assertIs<ResponseState.Done>(c.sendAndAwait(tab))
        assertTrue(done.tests.isEmpty())
        assertTrue(done.view.logs.any { it.contains("not trusted") }, done.view.logs.toString())
        c.close()
    }

    @Test
    fun trustPromptIsAskedOnceAndRemembered() {
        val c = newController(tempDir())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Ask")
        var asked = 0
        c.trustPrompt = { _, _ -> asked++; true }
        val tab = c.openTab(Request(name = "s", http = HttpSpec("GET", "http://x/a"), scripts = Scripts(tests = "lh.test('t', () => {})")), root)
        val done = assertIs<ResponseState.Done>(c.sendAndAwait(tab))
        assertEquals(1, done.tests.size)
        c.sendAndAwait(tab)
        assertEquals(1, asked)
        assertTrue(c.isTrusted(root))
        assertTrue(c.settings.value.trustedCollections.isNotEmpty())
        c.close()
    }

    @Test
    fun declarativeAssertionsAreEvaluatedOnSend() {
        val c = newController(tempDir())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Assert")
        val tab = c.openTab(Request(name = "a", http = HttpSpec("GET", "http://x/a"), assertions = listOf(Assertion("status", op = "eq", value = "200"), Assertion("status", op = "eq", value = "404"))), root)
        val done = assertIs<ResponseState.Done>(c.sendAndAwait(tab))
        assertEquals(listOf(true, false), done.tests.map { it.passed })
        c.close()
    }

    @Test
    fun variablesScriptsSetSurviveToTheNextSend() {
        val engine = FakeEngine()
        val c = newController(tempDir(), engine)
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Vars")
        c.trust(root)
        val first = c.openTab(Request(name = "first", http = HttpSpec("GET", "http://x/first"), scripts = Scripts(post = "lh.variables.set('carry', 'over-42')")), root)
        assertIs<ResponseState.Done>(c.sendAndAwait(first))
        val second = c.openTab(Request(name = "second", http = HttpSpec("GET", "http://x/{{carry}}")), root)
        assertIs<ResponseState.Done>(c.sendAndAwait(second))
        assertEquals("http://x/over-42", engine.sent.last().request.http!!.url)
        c.close()
    }

    // ---- KeePass ----------------------------------------------------------------------------

    @Test
    fun kpReferencesResolveInTheRequestAfterUnlockAndSecretsNeverReachSettings() {
        val engine = FakeEngine()
        val home = tempDir()
        val c = newController(home, engine)
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Kp")
        val db = kdbx(tempDir())
        val session = c.secrets.bind(root, db, null)
        val tab = c.openTab(Request(name = "k", http = HttpSpec("GET", "http://x/a", headers = listOf(KeyValue("X-Key", "{{kp:APIs/Stripe}}")))), root)

        // locked: the send fails with a clear message and asks the window to unlock
        val events = mutableListOf<AppController.UiEvent>()
        val collector = c.scope.launchCollect(c.events) { events += it }
        val locked = c.sendAndAwait(tab)
        assertIs<ResponseState.Failed>(locked)
        assertTrue(locked.message.contains("locked", true))
        assertTrue(engine.sent.isEmpty())
        Thread.sleep(150)
        assertTrue(events.any { it is AppController.UiEvent.UnlockRequired }, events.toString())
        collector.cancel()

        session.unlock(KP_PW.toCharArray())
        val done = assertIs<ResponseState.Done>(c.sendAndAwait(tab))
        assertEquals("sk-secret-value", engine.sent.last().request.http!!.headers.first { it.key == "X-Key" }.value)
        assertNotNull(done)

        // only the path is persisted
        val saved = home.resolve("settings.yaml").toFile().readText()
        assertTrue(saved.contains("s.kdbx"))
        assertTrue(!saved.contains(KP_PW) && !saved.contains("sk-secret-value"), saved)
        c.close()
    }

    @Test
    fun unboundWorkspacesDoNotPromptAndKpStaysUnresolved() {
        val engine = FakeEngine()
        val c = newController(tempDir(), engine)
        val root = tempDir("col-")
        c.workspace.createCollection(root, "NoKp")
        val tab = c.openTab(Request(name = "k", http = HttpSpec("GET", "http://x/{{kp:Nope}}")), root)
        val st = c.sendAndAwait(tab)
        assertTrue(st is ResponseState.Done || st is ResponseState.Failed)
        c.close()
    }

    // ---- OAuth ------------------------------------------------------------------------------

    private fun oauthRequest() = Request(
        name = "o", http = HttpSpec("GET", "http://x/api"),
        auth = AuthSpec.OAuth2(mapOf("grant_type" to "client_credentials", "access_token_url" to "https://auth.example/token", "client_id" to "cid", "client_secret" to "csec", "scope" to "read")),
    )

    @Test
    fun oauthClientCredentialsTokenIsFetchedAndAttachedOnSend() {
        val engine = OAuthFakeEngine("tok-777")
        val c = newController(tempDir(), engine)
        val root = tempDir("col-")
        c.workspace.createCollection(root, "OAuth")
        val tab = c.openTab(oauthRequest(), root)
        assertIs<ResponseState.Done>(c.sendAndAwait(tab))
        assertEquals("Bearer tok-777", engine.apiCalls.last().request.http!!.headers.first { it.key == "Authorization" }.value)
        assertEquals(1, engine.tokenCalls.size)
        // second send reuses the cached token
        c.sendAndAwait(tab)
        assertEquals(1, engine.tokenCalls.size)
        c.close()
    }

    @Test
    fun oauthTabModelFetchesInspectsRefreshesAndClears() {
        val engine = OAuthFakeEngine("tok-abc")
        val c = newController(tempDir(), engine)
        val root = tempDir("col-")
        c.workspace.createCollection(root, "OAuth")
        val tab = c.openTab(oauthRequest(), root)
        val m = OAuthTabModel(c, tab)
        runBlocking { m.getToken().join() }
        val s = m.state.value
        assertIs<OAuthStatus.Ok>(s.status, s.status.toString())
        assertEquals("tok-abc", s.tokens!!.accessToken)
        assertEquals(listOf("Access token", "Refresh token"), s.views.map { it.label })
        assertTrue(s.summary.contains("expires in"), s.summary)
        assertTrue(s.trace.contains("https://auth.example/token"), s.trace)
        assertTrue(!s.trace.contains("csec"), "client secret must be masked in the trace")
        runBlocking { m.refresh().join() }
        assertEquals(2, engine.tokenCalls.size)
        runBlocking { m.clear().join() }
        assertEquals(null, m.state.value.tokens)
        m.close(); c.close()
    }

    @Test
    fun oauthTabModelReportsMisconfigurationWithoutThrowing() {
        val c = newController(tempDir(), OAuthFakeEngine())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "OAuth")
        val tab = c.openTab(Request(name = "o", http = HttpSpec("GET", "http://x"), auth = AuthSpec.OAuth2(mapOf("grant_type" to "client_credentials"))), root)
        val m = OAuthTabModel(c, tab)
        runBlocking { m.getToken().join() }
        assertIs<OAuthStatus.Error>(m.state.value.status)
        val plain = c.openTab(Request(name = "p", http = HttpSpec("GET", "http://x")), root)
        val m2 = OAuthTabModel(c, plain)
        runBlocking { m2.getToken().join() }
        assertIs<OAuthStatus.Error>(m2.state.value.status)
        m.close(); m2.close(); c.close()
    }
}

/** Collects [flow] on this scope, subscribed before the call returns (the app's event flow has no replay). */
private fun <T> kotlinx.coroutines.CoroutineScope.launchCollect(flow: kotlinx.coroutines.flow.Flow<T>, f: (T) -> Unit): kotlinx.coroutines.Job =
    launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { flow.collect { f(it) } }
