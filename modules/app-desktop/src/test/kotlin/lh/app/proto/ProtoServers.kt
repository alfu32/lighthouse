package lh.app.proto

// In-process servers on 127.0.0.1 for the protocol editor tests (same shapes as modules/e2e, which cannot be depended on).

import com.google.protobuf.Descriptors
import com.google.protobuf.DynamicMessage
import com.sun.net.httpserver.HttpServer
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors
import io.grpc.ServerServiceDefinition
import io.grpc.ServiceDescriptor
import io.grpc.Status
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.protobuf.ProtoFileDescriptorSupplier
import io.grpc.protobuf.ProtoServiceDescriptorSupplier
import io.grpc.protobuf.services.ProtoReflectionServiceV1
import io.grpc.stub.ServerCalls
import lh.grpc.GrpcSchema
import lh.grpc.dynamicMethod
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")

/** What a server saw: lower-cased header names. */
class SeenRequest(val method: String, val path: String, val headers: Map<String, String>, val body: String)

private fun com.sun.net.httpserver.HttpExchange.seen(): SeenRequest = SeenRequest(
    requestMethod, requestURI.rawPath + (requestURI.rawQuery?.let { "?$it" } ?: ""),
    requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, requestBody.readBytes().toString(Charsets.UTF_8),
)

private fun jstr(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

const val TEST_SDL = """
"Root query"
type Query {
  "Greets someone"
  hello(name: String): String
  "The Authorization header the server saw"
  auth: String
  user(id: ID!): User
}
type Mutation { rename(id: ID!, name: String!): User }
type Subscription { tick: Int }
"A person"
type User { id: ID! name: String role: Role }
enum Role { ADMIN GUEST }
"""

private fun toJson(v: Any?): String = when (v) {
    null -> "null"
    is String -> jstr(v)
    is Number, is Boolean -> v.toString()
    is Map<*, *> -> v.entries.joinToString(",", "{", "}") { jstr(it.key.toString()) + ":" + toJson(it.value) }
    is Iterable<*> -> v.joinToString(",", "[", "]") { toJson(it) }
    else -> jstr(v.toString())
}

/** GraphQL over HTTP executed by graphql-java against [TEST_SDL], so introspection, validation and queries are real. */
class GraphQlHttpServer : AutoCloseable {
    val seen: MutableList<SeenRequest> = Collections.synchronizedList(mutableListOf())
    @Volatile private var auth: String = ""
    private val engine: graphql.GraphQL = run {
        val wiring = graphql.schema.idl.RuntimeWiring.newRuntimeWiring()
            .type("Query") { t ->
                t.dataFetcher("hello") { env -> "hello " + (env.getArgument<String>("name") ?: "world") }
                    .dataFetcher("auth") { _ -> auth }
                    .dataFetcher("user") { env -> mapOf("id" to env.getArgument<String>("id"), "name" to "Ada", "role" to "ADMIN") }
            }.build()
        graphql.GraphQL.newGraphQL(graphql.schema.idl.SchemaGenerator().makeExecutableSchema(graphql.schema.idl.SchemaParser().parse(TEST_SDL), wiring)).build()
    }
    private val server = HttpServer.create(InetSocketAddress(LOOPBACK, 0), 0).apply {
        createContext("/graphql") { ex ->
            val r = ex.seen(); seen += r
            auth = r.headers["authorization"].orEmpty()
            val body = kotlinx.serialization.json.Json.parseToJsonElement(r.body) as kotlinx.serialization.json.JsonObject
            fun any(e: kotlinx.serialization.json.JsonElement?): Any? = when (e) {
                null, is kotlinx.serialization.json.JsonNull -> null
                is kotlinx.serialization.json.JsonObject -> e.mapValues { any(it.value) }
                is kotlinx.serialization.json.JsonArray -> e.map { any(it) }
                is kotlinx.serialization.json.JsonPrimitive -> if (e.isString) e.content else e.content.toBooleanStrictOrNull() ?: e.content.toLongOrNull() ?: e.content.toDouble()
            }
            @Suppress("UNCHECKED_CAST")
            val input = graphql.ExecutionInput.newExecutionInput().query((any(body["query"]) as? String).orEmpty())
                .operationName(any(body["operationName"]) as? String).variables((any(body["variables"]) as? Map<String, Any?>) ?: emptyMap()).build()
            val b = toJson(engine.execute(input).toSpecification()).toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }; ex.close()
        }
        start()
    }
    val url get() = "http://127.0.0.1:${server.address.port}/graphql"
    override fun close() = server.stop(0)
}

/** `graphql-transport-ws`: ack, then three `next` frames and `complete` per subscription. */
class GraphQlWsServer : AutoCloseable {
    val server = MockWebServer().also { it.start(LOOPBACK, 0) }
    val frames: MutableList<String> = Collections.synchronizedList(mutableListOf())
    fun expect(): RecordedRequest? = server.takeRequest(5, TimeUnit.SECONDS)
    fun arm() {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                frames += text
                when {
                    "connection_init" in text -> webSocket.send("""{"type":"connection_ack"}""")
                    "\"subscribe\"" in text -> {
                        for (i in 1..3) webSocket.send("""{"id":"1","type":"next","payload":{"data":{"tick":$i}}}""")
                        webSocket.send("""{"id":"1","type":"complete"}""")
                    }
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
        }).build())
    }
    val url get() = "http://127.0.0.1:${server.port}/graphql"
    override fun close() = server.close()
}

/** Plain WebSocket: greets on open, echoes `echo:<text>` for every text frame. */
class WsEchoServer : AutoCloseable {
    val server = MockWebServer().also { it.start(LOOPBACK, 0) }
    val received: MutableList<String> = Collections.synchronizedList(mutableListOf())
    fun arm() {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send("welcome") }
            override fun onMessage(webSocket: WebSocket, text: String) { received += text; webSocket.send("echo:$text") }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason) }
        }).build())
    }
    fun upgrade(): RecordedRequest? = server.takeRequest(5, TimeUnit.SECONDS)
    val url get() = "ws://127.0.0.1:${server.port}/ws"
    override fun close() = server.close()
}

/** SSE: three events (`tick` with ids 1..3), then the stream ends. */
class SseServer : AutoCloseable {
    val seen: MutableList<SeenRequest> = Collections.synchronizedList(mutableListOf())
    private val server = HttpServer.create(InetSocketAddress(LOOPBACK, 0), 0).apply {
        createContext("/events") { ex ->
            val r = ex.seen(); seen += r
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { o ->
                val col = r.headers["x-collection"].orEmpty()
                for (i in 1..3) { o.write("id: $i\nevent: tick\ndata: {\"n\":$i,\"col\":${jstr(col)}}\n\n".toByteArray()); o.flush() }
            }
            ex.close()
        }
        start()
    }
    val url get() = "http://127.0.0.1:${server.address.port}/events"
    override fun close() = server.stop(0)
}

/** Line protocol over TCP: replies `PONG <line>` to every `PING <line>\n`, then closes. */
class LineServer : AutoCloseable {
    val received: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val socket: ServerSocket = ServerSocket(0, 50, LOOPBACK)
    private val thread = thread(isDaemon = true, name = "e2e-line-server") {
        while (!socket.isClosed) {
            val c = try { socket.accept() } catch (_: Exception) { break }
            thread(isDaemon = true) {
                c.use {
                    val line = buildString { while (true) { val b = it.getInputStream().read(); if (b < 0 || b == '\n'.code) break; append(b.toChar()) } }
                    received += line
                    it.getOutputStream().write("PONG ${line.removePrefix("PING ")}\n".toByteArray()); it.getOutputStream().flush()
                }
            }
        }
    }
    val port get() = socket.localPort
    override fun close() { socket.close() }
}

/** UDP echo with a prefix. */
class UdpServer : AutoCloseable {
    val received: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val socket = DatagramSocket(InetSocketAddress(LOOPBACK, 0))
    private val thread = thread(isDaemon = true, name = "e2e-udp-server") {
        val buf = ByteArray(2048)
        while (!socket.isClosed) {
            val p = DatagramPacket(buf, buf.size)
            try { socket.receive(p) } catch (_: Exception) { break }
            val text = String(p.data, 0, p.length)
            received += text
            val reply = "udp:$text".toByteArray()
            socket.send(DatagramPacket(reply, reply.size, p.socketAddress))
        }
    }
    val port get() = socket.localPort
    override fun close() { socket.close() }
}

const val HELLO_PROTO = """
syntax = "proto3";
package lh.e2e;
import "common/common.proto";
message HelloRequest { string name = 1; int32 count = 2; }
message HelloReply { string text = 1; int32 n = 2; string collection = 3; string auth = 4; lh.e2e.common.Tag tag = 5; }
service Greeter {
  rpc SayHello(HelloRequest) returns (HelloReply);
  rpc Countdown(HelloRequest) returns (stream HelloReply);
  rpc Fail(HelloRequest) returns (HelloReply);
  rpc Collect(stream HelloRequest) returns (HelloReply);
  rpc Chat(stream HelloRequest) returns (stream HelloReply);
}
"""
const val COMMON_PROTO = """
syntax = "proto3";
package lh.e2e.common;
message Tag { string label = 1; }
"""

/** A real gRPC server (netty) serving `lh.e2e.Greeter` from the same `.proto` the collection ships, with reflection. */
class GrpcGreeterServer(schema: GrpcSchema) : AutoCloseable {
    @Volatile var lastMetadata: Metadata? = null
    private val greeter = schema.service("lh.e2e.Greeter")!!
    private val server: Server

    init {
        val supplier = object : ProtoFileDescriptorSupplier, ProtoServiceDescriptorSupplier {
            override fun getFileDescriptor(): Descriptors.FileDescriptor = greeter.file
            override fun getServiceDescriptor(): Descriptors.ServiceDescriptor = greeter
        }
        val methods = greeter.methods.associate { it.name to dynamicMethod(schema.method("lh.e2e.Greeter", it.name)) }
        val sd = ServiceDescriptor.newBuilder(greeter.fullName).setSchemaDescriptor(supplier).also { b -> methods.values.forEach { b.addMethod(it) } }.build()
        fun reply(text: String, n: Int): DynamicMessage {
            val t = greeter.findMethodByName("SayHello").outputType
            val md = lastMetadata
            fun md(k: String) = md?.get(Metadata.Key.of(k, Metadata.ASCII_STRING_MARSHALLER)).orEmpty()
            return DynamicMessage.newBuilder(t).setField(t.findFieldByName("text"), text).setField(t.findFieldByName("n"), n)
                .setField(t.findFieldByName("collection"), md("x-collection")).setField(t.findFieldByName("auth"), md("authorization")).build()
        }
        fun field(m: DynamicMessage, n: String): Any = m.getField(m.descriptorForType.findFieldByName(n))
        val def = ServerServiceDefinition.builder(sd)
            .addMethod(methods["SayHello"]!!, ServerCalls.asyncUnaryCall { req, out -> out.onNext(reply("hello ${field(req, "name")}", 1)); out.onCompleted() })
            .addMethod(methods["Countdown"]!!, ServerCalls.asyncServerStreamingCall { req, out ->
                for (i in field(req, "count") as Int downTo 1) out.onNext(reply("t-$i", i)); out.onCompleted()
            })
            .addMethod(methods["Fail"]!!, ServerCalls.asyncUnaryCall<DynamicMessage, DynamicMessage> { _, out -> out.onError(Status.NOT_FOUND.withDescription("nope").asRuntimeException()) })
            // client streaming: one reply after the client half-closed, listing the names it sent
            .addMethod(methods["Collect"]!!, ServerCalls.asyncClientStreamingCall { out ->
                val names = java.util.Collections.synchronizedList(ArrayList<String>())
                object : io.grpc.stub.StreamObserver<DynamicMessage> {
                    override fun onNext(v: DynamicMessage) { names += field(v, "name") as String }
                    override fun onError(t: Throwable) {}
                    override fun onCompleted() { out.onNext(reply(names.joinToString(","), names.size)); out.onCompleted() }
                }
            })
            // bidi: every message is answered at once, so a test can interleave sends and receives
            .addMethod(methods["Chat"]!!, ServerCalls.asyncBidiStreamingCall { out ->
                var n = 0
                object : io.grpc.stub.StreamObserver<DynamicMessage> {
                    override fun onNext(v: DynamicMessage) { out.onNext(reply("re:${field(v, "name")}", ++n)) }
                    override fun onError(t: Throwable) {}
                    override fun onCompleted() { out.onCompleted() }
                }
            })
            .build()
        val recorder = object : ServerInterceptor {
            override fun <Q, R> interceptCall(call: ServerCall<Q, R>, headers: Metadata, next: ServerCallHandler<Q, R>): ServerCall.Listener<Q> {
                lastMetadata = headers
                val wrapped = object : io.grpc.ForwardingServerCall.SimpleForwardingServerCall<Q, R>(call) {
                    override fun sendHeaders(h: Metadata) { h.put(Metadata.Key.of("x-header", Metadata.ASCII_STRING_MARSHALLER), "h1"); super.sendHeaders(h) }
                    override fun close(status: Status, trailers: Metadata) { trailers.put(Metadata.Key.of("x-trailer", Metadata.ASCII_STRING_MARSHALLER), "t1"); super.close(status, trailers) }
                }
                return next.startCall(wrapped, headers)
            }
        }
        server = NettyServerBuilder.forAddress(InetSocketAddress(LOOPBACK, 0))
            .addService(ServerInterceptors.intercept(def, recorder)).addService(ProtoReflectionServiceV1.newInstance()).build().start()
    }

    val target get() = "127.0.0.1:${server.port}"
    override fun close() { server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS) }
}
