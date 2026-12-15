package lh.runner

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import lh.exec.Capability
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.model.Request
import lh.model.Scripts
import lh.model.SseSpec
import lh.script.quickjs.QuickJsScriptEngine
import lh.http.HttpEngineConfig
import lh.storage.CollectionConfig
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `response.frames` in post-response scripts: direction, timestamp, type, event, id, size and data of every frame of a stream. */
class FrameMetadataRunTest {
    @TempDir lateinit var tmp: Path

    @BeforeEach fun requireNatives() = assumeTrue(QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform")

    private class Frames : ProtocolEngine {
        override val id = "sse"
        override val capabilities: Set<Capability> = setOf(Capability.STREAMING)
        override fun execute(request: ResolvedRequest): Flow<ExecEvent> = flow {
            emit(ExecEvent.Started(request.request.name))
            emit(ExecEvent.Message(Direction.OUT, "hello".toByteArray(), 5, mapOf("type" to "text")))
            emit(ExecEvent.Message(Direction.IN, """{"n":1}""".toByteArray(), 12, mapOf("type" to "event", "event" to "tick", "id" to "7")))
            emit(ExecEvent.Message(Direction.IN, byteArrayOf(0xFF.toByte(), 0x01), 20))
            emit(ExecEvent.Completed)
        }
    }

    @Test fun postScriptsSeeEveryFrameWithItsMetadata(): Unit {
        val req = Request(name = "s", protocol = "sse", sse = SseSpec(url = "http://x.test/e"), scripts = Scripts(post = """
            const f = lh.response.frames;
            lh.test("count", () => lh.expect(f.length).to.equal(3));
            lh.test("out frame", () => { lh.expect(f[0].direction).to.equal("out"); lh.expect(f[0].type).to.equal("text"); lh.expect(f[0].size).to.equal(5); lh.expect(f[0].time).to.equal(5); lh.expect(f[0].data).to.equal("hello"); });
            lh.test("sse frame", () => { lh.expect(f[1].direction).to.equal("in"); lh.expect(f[1].event).to.equal("tick"); lh.expect(f[1].id).to.equal("7"); lh.expect(f[1].json().n).to.equal(1); lh.expect(f[1].index).to.equal(1); });
            lh.test("binary frame", () => { lh.expect(f[2].binary).to.equal(true); lh.expect(f[2].type).to.equal("binary"); lh.expect(f[2].data).to.equal(undefined); lh.expect(f[2].bytes().length).to.equal(2); lh.expect(f[2].size).to.equal(2); });
            lh.test("incoming only", () => lh.expect(f.filter(x => x.direction === "in").length).to.equal(2));
        """.trimIndent()))
        val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c"), root = listOf(req))
        QuickJsScriptEngine(1).use { js ->
            val engines = mapOf("sse" to Frames())
            val http = Engines.default(HttpEngineConfig(cookieStore = null)).getValue("http")
            val item = runBlocking { Runner(engines, ScriptSessionHooks(js, EngineHttpBridge(http))).run(Planner.plan(col), null, RunOptions(scriptsTrusted = true)) }.items.single()
            assertEquals(5, item.tests.size, item.toString())
            item.tests.forEach { assertTrue(it.passed, it.toString()) }
        }
    }
}
