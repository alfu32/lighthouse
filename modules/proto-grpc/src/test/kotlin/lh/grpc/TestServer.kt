package lh.grpc

import com.google.protobuf.Descriptors
import com.google.protobuf.DynamicMessage
import io.grpc.BindableService
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors
import io.grpc.ServerServiceDefinition
import io.grpc.ServiceDescriptor
import io.grpc.Status
import io.grpc.TlsServerCredentials
import io.grpc.ForwardingServerCall
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.protobuf.ProtoFileDescriptorSupplier
import io.grpc.protobuf.ProtoServiceDescriptorSupplier
import io.grpc.protobuf.services.ProtoReflectionService
import io.grpc.protobuf.services.ProtoReflectionServiceV1
import io.grpc.stub.ServerCallStreamObserver
import io.grpc.stub.ServerCalls
import io.grpc.stub.StreamObserver
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch

const val COMMON_PROTO = """
syntax = "proto3";
package lh.common;
message Meta { string trace = 1; }
"""

const val ECHO_PROTO = """
syntax = "proto3";
package lh.test;
import "google/protobuf/timestamp.proto";
import "common/common.proto";

enum Color { COLOR_UNSPECIFIED = 0; RED = 1; BLUE = 2; }

message EchoRequest {
  message Inner { bool flag = 1; }
  string text = 1;
  int32 count = 2;
  repeated string tags = 3;
  map<string, int32> attrs = 4;
  Color color = 5;
  google.protobuf.Timestamp at = 6;
  oneof choice { string a = 7; int64 b = 8; }
  optional string note = 9;
  Inner inner = 10;
  lh.common.Meta meta = 11;
  bytes blob = 12;
}

message EchoReply { string text = 1; int32 n = 2; EchoRequest echo = 3; }

service Echo {
  rpc Unary(EchoRequest) returns (EchoReply);
  rpc ServerStream(EchoRequest) returns (stream EchoReply);
  rpc ClientStream(stream EchoRequest) returns (EchoReply);
  rpc Bidi(stream EchoRequest) returns (stream EchoReply);
  rpc Fail(EchoRequest) returns (EchoReply);
  rpc Slow(EchoRequest) returns (EchoReply);
}
"""

class ProtoDir(val root: Path) {
    val protoRoot: Path = root.resolve("protos")
    init {
        Files.createDirectories(protoRoot.resolve("common"))
        Files.writeString(protoRoot.resolve("common/common.proto"), COMMON_PROTO)
        Files.writeString(protoRoot.resolve("echo.proto"), ECHO_PROTO)
    }
    val echoPath: String get() = protoRoot.resolve("echo.proto").toString()
}

/** Real gRPC server on 127.0.0.1 (netty), serving the Echo service from dynamic descriptors. */
class TestServer(
    val schema: GrpcSchema,
    creds: io.grpc.ServerCredentials? = null,
    reflectionV1: Boolean = false,
    reflectionV1Alpha: Boolean = false,
) : AutoCloseable {
    @Volatile var lastMetadata: Metadata? = null
    val slowCallCancelled = CountDownLatch(1)
    val slowCallStarted = CountDownLatch(1)

    private val echo = schema.service("lh.test.Echo")!!
    private val server: Server

    val port: Int get() = server.port
    val target: String get() = "127.0.0.1:$port"

    init {
        val b = if (creds != null) NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0), creds)
        else NettyServerBuilder.forAddress(InetSocketAddress("127.0.0.1", 0))
        b.addService(ServerInterceptors.intercept(definition(), recorder()))
        if (reflectionV1) b.addService(ProtoReflectionServiceV1.newInstance())
        @Suppress("DEPRECATION")
        if (reflectionV1Alpha) b.addService(ProtoReflectionService.newInstance() as BindableService)
        server = b.build().start()
    }

    private fun recorder() = object : ServerInterceptor {
        override fun <Q, R> interceptCall(call: ServerCall<Q, R>, headers: Metadata, next: ServerCallHandler<Q, R>): ServerCall.Listener<Q> {
            lastMetadata = headers
            val wrapped = object : ForwardingServerCall.SimpleForwardingServerCall<Q, R>(call) {
                override fun sendHeaders(h: Metadata) {
                    h.put(Metadata.Key.of("x-header", Metadata.ASCII_STRING_MARSHALLER), "h1"); super.sendHeaders(h)
                }
                override fun close(status: Status, trailers: Metadata) {
                    trailers.put(Metadata.Key.of("x-trailer", Metadata.ASCII_STRING_MARSHALLER), "t1"); super.close(status, trailers)
                }
            }
            return next.startCall(wrapped, headers)
        }
    }

    private fun reply(text: String, n: Int, echoOf: DynamicMessage? = null): DynamicMessage {
        val t = echo.findMethodByName("Unary").outputType
        val b = DynamicMessage.newBuilder(t).setField(t.findFieldByName("text"), text).setField(t.findFieldByName("n"), n)
        if (echoOf != null) b.setField(t.findFieldByName("echo"), echoOf)
        return b.build()
    }

    private fun text(m: DynamicMessage) = m.getField(m.descriptorForType.findFieldByName("text")) as String
    private fun count(m: DynamicMessage) = m.getField(m.descriptorForType.findFieldByName("count")) as Int

    private fun definition(): ServerServiceDefinition {
        val supplier = object : ProtoFileDescriptorSupplier, ProtoServiceDescriptorSupplier {
            override fun getFileDescriptor(): Descriptors.FileDescriptor = echo.file
            override fun getServiceDescriptor(): Descriptors.ServiceDescriptor = echo
        }
        val methods = echo.methods.associate { it.name to dynamicMethod(it) }
        val sd = ServiceDescriptor.newBuilder(echo.fullName).setSchemaDescriptor(supplier)
            .also { sb -> methods.values.forEach { sb.addMethod(it) } }.build()
        val d = ServerServiceDefinition.builder(sd)

        d.addMethod(methods["Unary"]!!, ServerCalls.asyncUnaryCall { req, out ->
            out.onNext(reply("hello ${text(req)}", count(req), req)); out.onCompleted()
        })
        d.addMethod(methods["ServerStream"]!!, ServerCalls.asyncServerStreamingCall { req, out ->
            for (i in 1..count(req)) out.onNext(reply("${text(req)}#$i", i))
            out.onCompleted()
        })
        d.addMethod(methods["ClientStream"]!!, ServerCalls.asyncClientStreamingCall { out ->
            val texts = ArrayList<String>()
            object : StreamObserver<DynamicMessage> {
                override fun onNext(v: DynamicMessage) { texts += text(v) }
                override fun onError(t: Throwable) {}
                override fun onCompleted() { out.onNext(reply(texts.joinToString(","), texts.size)); out.onCompleted() }
            }
        })
        d.addMethod(methods["Bidi"]!!, ServerCalls.asyncBidiStreamingCall { out ->
            var n = 0
            object : StreamObserver<DynamicMessage> {
                override fun onNext(v: DynamicMessage) { out.onNext(reply("re:${text(v)}", ++n)) }
                override fun onError(t: Throwable) {}
                override fun onCompleted() { out.onCompleted() }
            }
        })
        d.addMethod(methods["Fail"]!!, ServerCalls.asyncUnaryCall<DynamicMessage, DynamicMessage> { _, out ->
            out.onError(Status.NOT_FOUND.withDescription("nope").asRuntimeException())
        })
        d.addMethod(methods["Slow"]!!, ServerCalls.asyncUnaryCall<DynamicMessage, DynamicMessage> { _, out ->
            slowCallStarted.countDown()
            (out as ServerCallStreamObserver<DynamicMessage>).setOnCancelHandler { slowCallCancelled.countDown() }
        })
        return d.build()
    }

    override fun close() { server.shutdownNow().awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS) }
}

/** Creates a TlsServerCredentials from PEM files (server cert + key, optional client-auth trust). */
fun serverCreds(cert: File, key: File, requireClientCert: File? = null): io.grpc.ServerCredentials {
    val b = TlsServerCredentials.newBuilder().keyManager(cert, key)
    if (requireClientCert != null) b.trustManager(requireClientCert).clientAuth(TlsServerCredentials.ClientAuth.REQUIRE)
    return b.build()
}
