package lh.e2e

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
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread

private val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")

/** What a server saw: lower-cased header names. */
class SeenRequest(val method: String, val path: String, val headers: Map<String, String>, val body: String)

private fun com.sun.net.httpserver.HttpExchange.seen(): SeenRequest = SeenRequest(
    requestMethod, requestURI.rawPath + (requestURI.rawQuery?.let { "?$it" } ?: ""),
    requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, requestBody.readBytes().toString(Charsets.UTF_8),
)

private fun jstr(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

/** GraphQL over HTTP: `{ hello }` answers with the caller's credentials echoed so tests can check inheritance and redaction. */
class GraphQlHttpServer : AutoCloseable {
    val seen: MutableList<SeenRequest> = Collections.synchronizedList(mutableListOf())
    private val server = HttpServer.create(InetSocketAddress(LOOPBACK, 0), 0).apply {
        createContext("/graphql") { ex ->
            val r = ex.seen(); seen += r
            val q = r.body
            val auth = r.headers["authorization"].orEmpty()
            val col = r.headers["x-collection"].orEmpty()
            val name = Regex("\"name\"\\s*:\\s*\"([^\"]*)\"").find(q)?.groupValues?.get(1) ?: "world"
            val data = if ("\"errors-please\"" in q || "boom" in q) """{"errors":[{"message":"boom"}],"data":null}"""
            else """{"data":{"hello":${jstr("hello $name")},"auth":${jstr(auth)},"collection":${jstr(col)}}}"""
            val b = data.toByteArray()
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

/** Line protocol over TCP (optionally TLS): replies `PONG <line>` to every `PING <line>\n`, then closes. */
class LineServer(tls: HeldCertificate? = null) : AutoCloseable {
    val received: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val socket: ServerSocket = if (tls == null) ServerSocket(0, 50, LOOPBACK) else {
        val certs = HandshakeCertificates.Builder().heldCertificate(tls).build()
        (certs.sslContext().serverSocketFactory.createServerSocket(0, 50, LOOPBACK) as SSLServerSocket)
    }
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
            .build()
        val recorder = object : ServerInterceptor {
            override fun <Q, R> interceptCall(call: ServerCall<Q, R>, headers: Metadata, next: ServerCallHandler<Q, R>): ServerCall.Listener<Q> { lastMetadata = headers; return next.startCall(call, headers) }
        }
        server = NettyServerBuilder.forAddress(InetSocketAddress(LOOPBACK, 0))
            .addService(ServerInterceptors.intercept(def, recorder)).addService(ProtoReflectionServiceV1.newInstance()).build().start()
    }

    val target get() = "127.0.0.1:${server.port}"
    override fun close() { server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS) }
}
