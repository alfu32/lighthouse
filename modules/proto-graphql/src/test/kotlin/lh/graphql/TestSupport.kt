package lh.graphql

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import lh.exec.ExecEvent
import lh.exec.ResolvedRequest
import lh.model.GraphQlSpec
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import java.net.InetAddress
import java.util.concurrent.TimeUnit

const val SDL = """
"Root query"
type Query {
  "Looks a user up"
  user("The id" id: ID!, role: Role = ADMIN): User
  users(filter: UserFilter): [User!]!
  old: String @deprecated(reason: "use user")
}
type Mutation { addUser(input: UserFilter!): User }
type Subscription { ticks: Int }
"A person"
type User { id: ID! name: String friends: [User!]! pet: Pet }
union Pet = Dog | Cat
type Dog { name: String bark: Boolean }
type Cat { name: String }
enum Role { ADMIN GUEST }
input UserFilter { name: String role: Role tags: [String!] }
"""

fun gql(url: String, query: String, variables: String = "{}", operationName: String? = null, transport: String = "graphql-transport-ws",
        headers: List<KeyValue> = emptyList(), http: HttpSpec? = null, vars: Map<String, String> = emptyMap()) =
    ResolvedRequest(Request(name = "g", protocol = "graphql", http = http,
        graphql = GraphQlSpec(url = url, query = query, variables = variables, operationName = operationName, headers = headers, subscriptionTransport = transport)), vars)

fun GraphQlEngine.run(r: ResolvedRequest): List<ExecEvent> = runBlocking { execute(r).toList() }

val List<ExecEvent>.messagesIn: List<String>
    get() = filterIsInstance<ExecEvent.Message>().filter { it.direction == lh.exec.Direction.IN }.map { String(it.payload) }
val List<ExecEvent>.messagesOut: List<String>
    get() = filterIsInstance<ExecEvent.Message>().filter { it.direction == lh.exec.Direction.OUT }.map { String(it.payload) }
val List<ExecEvent>.failed: ExecEvent.Failed? get() = filterIsInstance<ExecEvent.Failed>().singleOrNull()
val List<ExecEvent>.completed: Boolean get() = any { it is ExecEvent.Completed }
val List<ExecEvent>.logs: List<String> get() = filterIsInstance<ExecEvent.Log>().map { it.text }

fun json(body: String) = MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(body).build()

fun MockWebServer.take(): RecordedRequest = takeRequest(5, TimeUnit.SECONDS) ?: error("no request received")
fun MockWebServer.url(path: String = "/graphql") = "http://127.0.0.1:$port$path"

/** Returns Unit on purpose: JUnit 5 silently skips test methods with a non-void return type. */
fun withServer(block: (MockWebServer) -> Unit) {
    val s = MockWebServer()
    s.start(InetAddress.getByName("127.0.0.1"), 0)
    try { block(s) } finally { s.close() }
}
