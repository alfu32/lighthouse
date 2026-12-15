package lh.report

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import lh.exec.ExecEvent
import lh.model.TlsPolicy
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** FR-TLS-07: every report format says so when requests were sent with certificate verification switched off. */
class TlsWarningTest {
    private val warned = RunReport("api", 0, listOf(
        ItemResult("a", status = 200, tlsVerifyDisabled = true),
        ItemResult("b", folder = "f", status = 200, tlsVerifyDisabled = true),
        ItemResult("c", folder = "f", status = 200),
    ))
    private val clean = RunReport("api", 0, listOf(ItemResult("a", status = 200)))
    private val text = "TLS certificate verification was DISABLED for 2 request(s)"

    @Test fun `collector flags a request that logged the warning`() {
        val item = runBlocking {
            ReportCollector.collect("x", flowOf(ExecEvent.Started("x"), ExecEvent.Log("warn", TlsPolicy.VERIFY_DISABLED_WARNING), ExecEvent.Completed))
        }
        assertTrue(item.tlsVerifyDisabled)
        val other = runBlocking { ReportCollector.collect("x", flowOf(ExecEvent.Log("warn", "something else"), ExecEvent.Completed)) }
        assertFalse(other.tlsVerifyDisabled)
        assertEquals(2, warned.tlsVerifyDisabled)
        assertNull(clean.tlsWarning)
    }

    @Test fun `every format carries the warning line`() {
        for (r in listOf(ConsoleReporter(), ConsoleReporter(ansi = true), JsonReporter(), JUnitReporter(), HtmlReporter(), TapReporter(), GitHubReporter())) {
            assertTrue(r.render(warned).contains(text), "${r.id} lacks the warning")
            assertFalse(r.render(clean).contains("DISABLED"), "${r.id} warns without reason")
        }
    }

    @Test fun `json exposes counts and flags and junit stays well formed`() {
        val json = JsonReporter().toJson(warned)
        assertEquals("2", (json["summary"] as kotlinx.serialization.json.JsonObject)["tlsVerifyDisabled"].toString())
        assertTrue(json["warnings"].toString().contains(text))
        val items = json["items"] as kotlinx.serialization.json.JsonArray
        assertEquals(listOf("true", "true", "false"), items.map { (it as kotlinx.serialization.json.JsonObject)["tlsVerifyDisabled"].toString() })
        assertEquals("[]", JsonReporter().toJson(clean)["warnings"].toString())

        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(JUnitReporter().render(warned).byteInputStream())
        val props = doc.getElementsByTagName("property")
        val values = (0 until props.length).map { props.item(it).attributes.getNamedItem("name").nodeValue to props.item(it).attributes.getNamedItem("value").nodeValue }
        assertTrue(values.any { it.first == "lighthouse.warning" && it.second.contains(text) })
        assertEquals(listOf("1", "1"), values.filter { it.first == "lighthouse.tlsVerifyDisabled" }.map { it.second })
        assertEquals(0, DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(JUnitReporter().render(clean).byteInputStream()).getElementsByTagName("property").length)
    }
}
