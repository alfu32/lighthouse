import lh.model.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class YamlTest {
    private val sample = Request(
        name = "Create order",
        http = HttpSpec(
            method = "POST",
            url = "{{baseUrl}}/orders",
            headers = listOf(KeyValue("Content-Type", "application/json")),
            body = Body.Text("application/json", "{\n  \"sku\": \"{{sku}}\"\n}"),
        ),
        auth = AuthSpec.Bearer("{{token}}"),
        scripts = Scripts(post = "lh.test('ok', () => {});\nlh.variables.set('id', 1);"),
        assertions = listOf(Assertion("status", op = "eq", value = "201")),
    )

    @Test
    fun requestRoundTripsAndIsStable() {
        val text = LhYaml.encodeRequest(sample)
        assertTrue(text.startsWith("format: 1\n"), text)
        assertTrue(text.endsWith("\n") && !text.endsWith("\n\n"))
        assertEquals(sample, LhYaml.decodeRequest(text))
        assertEquals(text, LhYaml.encodeRequest(LhYaml.decodeRequest(text)))
    }

    @Test
    fun environmentRoundTrips() {
        val env = Environment("dev", listOf(KeyValue("baseUrl", "http://x"), KeyValue("tok", "", secret = true)))
        assertEquals(env, LhYaml.decodeEnvironment(LhYaml.encodeEnvironment(env)))
    }

    @Test
    fun unknownKeysAreTolerated() {
        val text = LhYaml.encodeRequest(sample) + "futureField: 42\n"
        assertEquals(sample, LhYaml.decodeRequest(text))
    }
}
