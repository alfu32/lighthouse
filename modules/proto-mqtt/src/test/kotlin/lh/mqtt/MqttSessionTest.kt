package lh.mqtt

import kotlinx.coroutines.runBlocking
import lh.model.KeyValue
import lh.model.MqttSpec
import lh.model.MqttWill
import lh.model.TlsPolicy
import lh.mqtt.testing.FakeMqttBroker
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MqttSessionTest {
    private fun spec(b: FakeMqttBroker, v: String, id: String = "c1") = MqttSpec(url = b.url, version = v, clientId = id)

    @Test fun `connect carries identity credentials will and flags in both versions`(): Unit = runBlocking {
        for (v in VERSIONS) FakeMqttBroker().use { b ->
            b.credentials = "alice" to "s3cret"
            Client(MqttSpec(url = b.url, version = v, clientId = "dev-1", cleanStart = false, keepAliveSeconds = 42, username = "alice", password = "s3cret",
                will = MqttWill("status/dev-1", "offline", qos = 1, retain = true), sessionExpirySeconds = 3600, userProperties = listOf(KeyValue("tenant", "t1")))).use { c ->
                c.session.connect()
                assertTrue(c.session.connected)
                val con = b.connects.single()
                assertEquals("dev-1", con.clientId); assertEquals(if (v == "5") 5 else 4, con.level); assertFalse(con.cleanStart); assertEquals(42, con.keepAlive)
                assertEquals("alice", con.username); assertEquals("s3cret", con.password)
                assertEquals("status/dev-1", con.will!!.topic); assertEquals("offline", con.will!!.text); assertEquals(1, con.will!!.qos); assertTrue(con.will!!.retain)
                if (v == "5") { assertEquals(3600L, con.props.long(MqttCodec.P_SESSION_EXPIRY)); assertEquals(listOf("tenant" to "t1"), con.props.userProperties) }
                val e = c.events.filterIsInstance<MqttEvent.Connected>().let { await("Connected event") { c.events.any { it is MqttEvent.Connected } }; c.events.filterIsInstance<MqttEvent.Connected>().single() }
                assertEquals("dev-1", e.clientId); assertFalse(e.sessionPresent)
                c.session.disconnect()
                assertTrue(b.awaitPacket("DISCONNECT"))
                assertNull(c.awaitDisconnected().error)
            }
        }
    }

    @Test fun `a blank client id is generated and a clean session is the default`(): Unit = runBlocking {
        FakeMqttBroker().use { b ->
            Client(MqttSpec(url = b.url)).use { c ->
                c.session.connect()
                val con = b.connects.single()
                assertTrue(con.clientId.matches(Regex("lh-[0-9a-f]{12}")), con.clientId); assertEquals(c.session.clientId, con.clientId)
                assertTrue(con.cleanStart); assertEquals(4, con.level); assertEquals(60, con.keepAlive); assertNull(con.username); assertNull(con.will)
            }
        }
    }

    @Test fun `wrong credentials are refused with the brokers reason`(): Unit = runBlocking {
        for (v in VERSIONS) FakeMqttBroker().use { b ->
            b.credentials = "alice" to "right"
            Client(spec(b, v).copy(username = "alice", password = "wrong")).use { c ->
                val e = assertFailsWith<MqttException> { c.session.connect() }
                assertTrue(e.message!!.contains("bad user name or password"), e.message)
                if (v == "5") assertTrue(e.message!!.contains("wrong credentials"), e.message)
                assertFalse(c.session.connected)
                assertFailsWith<MqttException> { c.session.publish("a", byteArrayOf()) }
            }
        }
    }

    @Test fun `mqtt 3_1_1 refuses a password without a user name before sending it`(): Unit = runBlocking {
        FakeMqttBroker().use { b ->
            Client(spec(b, "3.1.1").copy(password = "p")).use { c -> assertFailsWith<MqttException> { c.session.connect() } }
            assertTrue(b.connects.isEmpty())
        }
    }

    @Test fun `publish and receive at qos 0 1 and 2 with the full handshakes`(): Unit = runBlocking {
        for (v in VERSIONS) FakeMqttBroker().use { b ->
            Client(spec(b, v, "sub")).use { sub -> Client(spec(b, v, "pub")).use { pub ->
                sub.session.connect(); pub.session.connect()
                assertEquals(2, sub.session.subscribe("t/#", qos = 2))
                pub.session.publish("t/q0", "zero".toByteArray(), qos = 0)
                pub.session.publish("t/q1", "one".toByteArray(), qos = 1)
                pub.session.publish("t/q2", "two".toByteArray(), qos = 2)
                val got = sub.awaitReceived(3)
                assertEquals(listOf("t/q0=zero/0", "t/q1=one/1", "t/q2=two/2"), got.map { "${it.topic}=${it.text}/${it.qos}" })
                assertTrue(got.none { it.retain || it.dup })
                assertEquals(listOf(0, 1, 2), b.published.map { it.qos })
                // publisher side: PUBREL for its QoS 2; subscriber side: PUBACK for QoS 1, PUBREC + PUBCOMP for QoS 2
                assertTrue(b.awaitPacket("PUBCOMP") && b.awaitPacket("PUBACK") && b.awaitPacket("PUBREC") && b.awaitPacket("PUBREL"), b.packets.toString())
                await("three Published events") { pub.events.count { it is MqttEvent.Published } >= 3 }
                assertEquals(3, pub.events.count { it is MqttEvent.Published })
            } }
        }
    }

    @Test fun `granted qos caps delivery and wildcards select topics`(): Unit = runBlocking {
        FakeMqttBroker().use { b ->
            Client(spec(b, "3.1.1")).use { c ->
                c.session.connect()
                assertEquals(0, c.session.subscribe("home/+/temp", qos = 0))
                assertEquals(1, c.session.subscribe("alerts/#", qos = 1))
                b.publish("home/kitchen/temp", "21", qos = 2)
                b.publish("home/kitchen/humidity", "55", qos = 2)
                b.publish("home/a/b/temp", "0", qos = 2)
                b.publish("alerts/fire/kitchen", "!", qos = 2)
                b.publish("alerts", "root", qos = 0)
                assertEquals(listOf("home/kitchen/temp/0", "alerts/fire/kitchen/1", "alerts/0"), c.awaitReceived(3).map { "${it.topic}/${it.qos}" })
            }
        }
    }

    @Test fun `retained messages arrive on subscribe with the retain flag and an empty payload clears them`(): Unit = runBlocking {
        for (v in VERSIONS) FakeMqttBroker().use { b ->
            Client(spec(b, v, "p")).use { p ->
                p.session.connect()
                p.session.publish("cfg/a", "1".toByteArray(), qos = 1, retain = true)
                p.session.publish("cfg/b", "2".toByteArray(), qos = 1, retain = true)
                p.session.publish("cfg/b", ByteArray(0), qos = 1, retain = true)
                assertEquals(setOf("cfg/a"), b.retained.keys.toSet())
                Client(spec(b, v, "late")).use { late ->
                    late.session.connect(); late.session.subscribe("cfg/#", 1)
                    val m = late.awaitReceived(1).single()
                    assertEquals("cfg/a", m.topic); assertEquals("1", m.text); assertTrue(m.retain)
                    p.session.publish("cfg/c", "3".toByteArray(), qos = 0, retain = true)
                    assertFalse(late.awaitReceived(2)[1].retain, "a live message is not flagged retained")
                }
            }
        }
    }

    @Test fun `the will is published when the connection drops but not after a clean disconnect`(): Unit = runBlocking {
        for (v in VERSIONS) FakeMqttBroker().use { b ->
            Client(spec(b, v, "watch")).use { watch ->
                watch.session.connect(); watch.session.subscribe("#", 1)
                val polite = Client(spec(b, v, "polite").copy(will = MqttWill("gone/polite", "bye")))
                polite.session.connect(); polite.session.disconnect(); polite.close()
                assertTrue(b.awaitPacket("DISCONNECT"))
                val rude = Client(spec(b, v, "rude").copy(will = MqttWill("gone/rude", "crashed", qos = 1)))
                rude.session.connect(); rude.close()
                val first = watch.awaitReceived(1).first()
                assertEquals("gone/rude", first.topic); assertEquals("crashed", first.text)
                assertEquals(1, watch.received.size, "the clean disconnect must not have produced a will: ${watch.received}")
            }
        }
    }

    @Test fun `an inbound qos 2 message that is sent twice is delivered once`(): Unit = runBlocking {
        for (v in VERSIONS) FakeMqttBroker().use { b ->
            b.duplicateQos2 = true
            Client(spec(b, v)).use { c ->
                c.session.connect(); c.session.subscribe("x", 2)
                b.publish("x", "once", qos = 2)
                b.publish("x", "marker", qos = 0)
                assertTrue(b.awaitPacket("PUBCOMP"))
                assertEquals(listOf("once", "marker"), c.awaitReceived(2).map { it.text })
                assertEquals(2, b.packets.count { it == "PUBREC" }, "each copy is answered with PUBREC")
                assertEquals(2, c.received.size)
            }
        }
    }

    @Test fun `unsubscribe stops delivery`(): Unit = runBlocking {
        for (v in VERSIONS) FakeMqttBroker().use { b ->
            Client(spec(b, v)).use { c ->
                c.session.connect(); c.session.subscribe("a", 0); c.session.subscribe("b", 0)
                c.session.unsubscribe("a")
                assertEquals(1, b.subscriptionCount())
                b.publish("a", "dropped"); b.publish("b", "kept")
                assertEquals(listOf("kept"), c.awaitReceived(1).map { it.text })
                assertTrue(c.events.any { it is MqttEvent.Unsubscribed && it.filter == "a" })
            }
        }
    }

    @Test fun `a refused subscription and an invalid filter are errors`(): Unit = runBlocking {
        for (v in VERSIONS) FakeMqttBroker().use { b ->
            b.refusedFilters += "secret/#"
            Client(spec(b, v)).use { c ->
                c.session.connect()
                assertTrue(assertFailsWith<MqttException> { c.session.subscribe("secret/#", 1) }.message!!.contains("refused"))
                assertFailsWith<MqttException> { c.session.subscribe("a/#/b") }
                assertFailsWith<MqttException> { c.session.publish("a/+", byteArrayOf()) }
                assertEquals(0, b.subscriptionCount()); assertEquals(1, b.packets.count { it == "SUBSCRIBE" })
                assertEquals(0, c.session.subscribe("ok"), "the session stays usable")
            }
        }
    }

    @Test fun `a missing acknowledgement times out with a clear message`(): Unit = runBlocking {
        FakeMqttBroker().use { b ->
            b.blackHoleTopics += "void"
            Client(spec(b, "3.1.1"), ackTimeoutMs = 150).use { c ->
                c.session.connect()
                assertTrue(assertFailsWith<MqttException> { c.session.publish("void", "x".toByteArray(), qos = 1) }.message!!.contains("no PUBACK"))
                assertTrue(assertFailsWith<MqttException> { c.session.publish("void", "x".toByteArray(), qos = 2) }.message!!.contains("no PUBREC"))
                c.session.publish("fine", "x".toByteArray(), qos = 1)
                assertEquals(0, c.events.count { it is MqttEvent.Published && it.message.topic == "void" })
            }
        }
    }

    @Test fun `mqtt 5 properties travel both ways and a refused publish names the reason`(): Unit = runBlocking {
        FakeMqttBroker().use { b ->
            b.unauthorizedTopics += "admin/cmd"
            Client(spec(b, "5")).use { c ->
                c.session.connect(); c.session.subscribe("req/#", 1)
                c.session.publish(MqttMessage("req/1", "{}".toByteArray(), qos = 1, contentType = "application/json", responseTopic = "resp/1", userProperties = listOf("trace" to "abc", "trace" to "def")))
                val m = c.awaitReceived(1).single()
                assertEquals("application/json", m.contentType); assertEquals("resp/1", m.responseTopic); assertEquals(listOf("trace" to "abc", "trace" to "def"), m.userProperties)
                for (q in 1..2) assertTrue(assertFailsWith<MqttException> { c.session.publish("admin/cmd", "x".toByteArray(), qos = q) }.message!!.contains("not authorized"))
                assertFalse(b.packets.contains("PUBREL"), "a refused QoS 2 publish is not released")
            }
        }
    }

    @Test fun `binary payloads are not altered`(): Unit = runBlocking {
        val bytes = ByteArray(70_000) { (it * 31).toByte() }
        FakeMqttBroker().use { b ->
            Client(spec(b, "5")).use { c ->
                c.session.connect(); c.session.subscribe("bin", 1)
                c.session.publish("bin", bytes, qos = 1)
                assertContentEquals(bytes, c.awaitReceived(1).single().payload)
            }
        }
    }

    @Test fun `a dropped connection and a server disconnect are reported and end the session`(): Unit = runBlocking {
        FakeMqttBroker().use { b ->
            Client(spec(b, "3.1.1")).use { c ->
                c.session.connect(); b.dropClients()
                val d = c.awaitDisconnected()
                assertTrue(d.reason.contains("closed the connection") || d.reason.contains("connection lost"), "3.1.1 drop: the reason names the lost connection, got '${d.reason}'")
                assertFalse(c.session.connected, "3.1.1 drop: the session is no longer connected after the Disconnected event (reason '${d.reason}')")
                assertFailsWith<MqttException>("3.1.1 drop: subscribe on an ended session must fail") { c.session.subscribe("a") }
            }
            Client(spec(b, "5")).use { c ->
                c.session.connect(); b.disconnectClients(0x8B)
                val d = c.awaitDisconnected()
                assertTrue(d.reason.contains("server shutting down"), "5 disconnect 0x8B: the reason is the DISCONNECT's reason code (a 'connection lost' here means the packet was not read before the close), got '${d.reason}'")
                assertNotNull(d.error, "5 disconnect 0x8B: a reason code >= 0x80 is reported as an error (reason '${d.reason}')")
            }
        }
    }

    @Test fun `keep alive pings are sent and a silent broker is detected`(): Unit = runBlocking {
        FakeMqttBroker().use { b ->
            Client(spec(b, "3.1.1").copy(keepAliveSeconds = 1)).use { c ->
                c.session.connect()
                assertTrue(b.awaitPacket("PINGREQ", 2, timeoutMs = 6000), b.packets.toString())
                assertTrue(c.session.connected, "answered pings keep the session alive")
                b.ignorePings = true
                assertTrue(c.awaitDisconnected(8000).reason.contains("keep-alive timeout"))
            }
        }
    }

    @Test fun `connection refused and a missing connack fail the connect`(): Unit = runBlocking {
        Client(MqttSpec(url = "mqtt://127.0.0.1:1", connectTimeoutMs = 2000)).use { c -> assertFailsWith<IOException> { c.session.connect() } }
        // A server that accepts but never answers.
        java.net.ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { silent ->
            Client(MqttSpec(url = "mqtt://127.0.0.1:${silent.localPort}", connectTimeoutMs = 300)).use { c ->
                assertTrue(assertFailsWith<MqttException> { c.session.connect() }.message!!.contains("no CONNACK"))
            }
        }
    }

    @Test fun `mqtts follows the trust policy`(): Unit = runBlocking {
        val cert = HeldCertificate.Builder().commonName("fake-broker").addSubjectAlternativeName("127.0.0.1").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val pem = Files.createTempFile("lh-mqtt-ca", ".pem")
        try {
            Files.writeString(pem, cert.certificatePem())
            val server = serverTls.sslContext().serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            FakeMqttBroker(server, "mqtts").use { b ->
                Client(spec(b, "3.1.1")).use { c -> assertFailsWith<IOException> { c.session.connect() }; assertFalse(c.session.connected) }
                assertTrue(b.connects.isEmpty(), "nothing is sent to an untrusted server")
                Client(spec(b, "3.1.1"), TlsPolicy(verify = true, useSystemStore = true, trustedCerts = listOf(pem.toString()))).use { c ->
                    c.session.connect(); c.session.subscribe("s", 1); c.session.publish("s", "tls".toByteArray(), qos = 1)
                    assertEquals("tls", c.awaitReceived(1).single().text)
                }
                Client(spec(b, "5"), TlsPolicy(verify = false, useSystemStore = true, trustedCerts = emptyList())).use { c -> c.session.connect(); assertTrue(c.session.connected) }
            }
        } finally { Files.deleteIfExists(pem) }
    }

    @Test fun `mqtt over websocket uses binary frames the mqtt subprotocol and custom headers`(): Unit = runBlocking {
        FakeMqttBroker().use { b ->
            MockWebServer().use { web ->
                web.start(InetAddress.getByName("127.0.0.1"), 0)
                web.enqueue(MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    private val pipeOut = java.io.PipedOutputStream(); private val pipeIn = java.io.PipedInputStream(pipeOut, 1 shl 20)
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val out = object : OutputStream() {
                            private val buf = ByteArrayOutputStream()
                            override fun write(x: Int) { buf.write(x) }
                            override fun write(x: ByteArray, off: Int, len: Int) { buf.write(x, off, len) }
                            override fun flush() { val bytes = buf.toByteArray(); buf.reset(); if (bytes.isNotEmpty()) webSocket.send(bytes.toByteString()) }
                        }
                        thread(isDaemon = true) { b.serve(pipeIn, out) { webSocket.close(1000, null) } }
                    }
                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) { pipeOut.write(bytes.toByteArray()); pipeOut.flush() }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { runCatching { pipeOut.close() }; webSocket.close(code, null) }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { runCatching { pipeOut.close() } }
                }).build())
                Client(MqttSpec(url = "ws://127.0.0.1:${web.port}/mqtt?x=1", version = "5", clientId = "ws-1", headers = listOf(KeyValue("X-Tenant", "t9"), KeyValue("X-Off", "n", enabled = false)))).use { c ->
                    c.session.connect(); c.session.subscribe("w/#", 1)
                    c.session.publish("w/1", ByteArray(5000) { 7 }, qos = 2)
                    assertEquals(5000, c.awaitReceived(1).single().payload.size)
                    c.session.disconnect()
                }
                val upgrade = web.takeRequest()
                assertEquals("mqtt", upgrade.headers["Sec-WebSocket-Protocol"]); assertEquals("t9", upgrade.headers["X-Tenant"]); assertNull(upgrade.headers["X-Off"])
                assertEquals("/mqtt?x=1", upgrade.target)
                assertEquals("ws-1", b.connects.single().clientId)
            }
        }
    }

    @Test fun `a websocket endpoint that refuses the upgrade fails the connect`(): Unit = runBlocking {
        MockWebServer().use { web ->
            web.start(InetAddress.getByName("127.0.0.1"), 0)
            web.enqueue(MockResponse.Builder().code(403).build())
            Client(MqttSpec(url = "ws://127.0.0.1:${web.port}/mqtt")).use { c ->
                assertTrue(assertFailsWith<IOException> { c.session.connect() }.message!!.contains("403"))
            }
        }
    }
}
