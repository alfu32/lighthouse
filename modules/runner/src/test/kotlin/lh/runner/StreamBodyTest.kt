package lh.runner

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import lh.vars.Redactor
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StreamBodyTest {
    private fun frames(vararg s: String) = s.map { it.toByteArray(Charsets.UTF_8) }

    @Test fun plainTextFramesAreQuotedAndJsonFramesAreEmbedded() {
        val body = StreamBody.asJsonArray(frames("welcome", """{"n":1}""", "[1,2]", "42", "true", "echo:hi e2e", "NaN", ""))
        val arr = Json.parseToJsonElement(body).jsonArray   // the whole body must itself be valid JSON
        assertEquals(8, arr.size)
        assertEquals("welcome", arr[0].jsonPrimitive.content); assertTrue(arr[0].jsonPrimitive.isString)
        assertEquals("""{"n":1}""", arr[1].toString())
        assertEquals("[1,2]", arr[2].toString())
        assertEquals("42", arr[3].toString()); assertEquals("true", arr[4].toString())
        assertTrue(arr[5].jsonPrimitive.isString); assertTrue(arr[6].jsonPrimitive.isString, "NaN is not JSON"); assertTrue(arr[7].jsonPrimitive.isString)
    }

    @Test fun binaryFramesBecomeBase64Strings() {
        val arr = Json.parseToJsonElement(StreamBody.asJsonArray(listOf(byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0x00)))).jsonArray
        assertEquals("base64://4A", arr[0].jsonPrimitive.content)
    }

    @Test fun redactsSecretsInTextFramesAndLeavesBinaryAlone() {
        val redactor = Redactor(setOf("hunter2"))
        assertEquals("pw=${redactor.redact("hunter2")}", String(StreamBody.redact("pw=hunter2".toByteArray(), redactor)))
        val bin = byteArrayOf(0xff.toByte(), 0x01)
        assertContentEquals(bin, StreamBody.redact(bin, redactor))
        val clean = "nothing here".toByteArray()
        assertTrue(StreamBody.redact(clean, redactor) === clean)
    }
}

class StreamFramesTest {
    @Test fun framesBeyondTheLimitsAreCountedNotKept() {
        val f = StreamBody.Frames(maxFrames = 3, maxBytes = 10)
        repeat(5) { f.add(byteArrayOf(1, 2)) }          // 3 kept (6 bytes), 2 dropped by the frame limit
        assertEquals(3, f.list.size); assertEquals(2, f.dropped)
        val g = StreamBody.Frames(maxFrames = 100, maxBytes = 5)
        g.add(ByteArray(4)); g.add(ByteArray(4))        // the second would exceed the byte limit
        assertEquals(1, g.list.size); assertEquals(1, g.dropped)
    }
}
