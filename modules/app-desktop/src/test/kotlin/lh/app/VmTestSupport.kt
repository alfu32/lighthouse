package lh.app

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.SettingsStore
import lh.exec.Capability
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.exec.Timings
import java.nio.file.Files
import java.nio.file.Path

/** Records what it was asked to send and answers with a canned response. */
class FakeEngine(
    private val status: Int = 200,
    private val body: String = """{"ok":true,"items":[1,2]}""",
    private val contentType: String = "application/json",
    private val fail: String? = null,
) : ProtocolEngine {
    override val id = "http"
    override val capabilities = emptySet<Capability>()
    val sent = mutableListOf<ResolvedRequest>()

    override fun execute(request: ResolvedRequest): Flow<ExecEvent> = flow {
        sent += request
        emit(ExecEvent.Started(request.request.name))
        if (fail != null) { emit(ExecEvent.Failed(fail)); return@flow }
        emit(ExecEvent.Log("info", "hello"))
        emit(ExecEvent.Response(HttpResponse(status, "OK", listOf("Content-Type" to contentType, "Set-Cookie" to "sid=abc; Path=/; HttpOnly"), body.toByteArray(), Timings(totalMs = 42))))
        emit(ExecEvent.Completed)
    }
}

fun tempDir(prefix: String = "lh-app-"): Path = Files.createTempDirectory(prefix)

fun newController(home: Path, engine: ProtocolEngine = FakeEngine(), browser: lh.auth.BrowserLauncher = lh.auth.NoBrowserLauncher): AppController = AppController(
    settingsStore = SettingsStore(home.resolve("settings.yaml")),
    history = HistoryStore(home.resolve("history.json")),
    engine = engine,
    cipher = null,
    recentsFile = home.resolve("recent.json"),
    oauthStore = lh.auth.InMemoryTokenStore(),
    browser = browser,
)

/** Answers `/token` like an OAuth server and everything else like [FakeEngine]; records every request. */
class OAuthFakeEngine(private val accessToken: String = "tok-123", private val inner: FakeEngine = FakeEngine()) : ProtocolEngine {
    override val id = "http"
    override val capabilities = emptySet<Capability>()
    val tokenCalls = mutableListOf<ResolvedRequest>()
    val apiCalls get() = inner.sent
    override fun execute(request: ResolvedRequest): Flow<ExecEvent> {
        val url = request.request.http?.url.orEmpty()
        if (!url.contains("/token")) return inner.execute(request)
        tokenCalls += request
        val json = """{"access_token":"$accessToken","token_type":"Bearer","expires_in":3600,"refresh_token":"ref-1","scope":"read"}"""
        return flow {
            emit(ExecEvent.Response(HttpResponse(200, "OK", listOf("Content-Type" to "application/json"), json.toByteArray(), Timings(totalMs = 5))))
            emit(ExecEvent.Completed)
        }
    }
}
