package lh.app

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import lh.app.vm.TlsBackend
import lh.app.vm.TlsTarget
import lh.app.vm.TrustedCert
import lh.exec.Capability
import lh.exec.CertInfo
import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.exec.TlsFailure
import lh.exec.TlsFailureReason
import lh.model.TlsConfig
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/** A real (public, key-less) test chain: a server certificate for api.internal.acme.test issued by "Acme Internal CA". Valid until 2046. */
object TlsFixtures {
    const val LEAF_PEM = """-----BEGIN CERTIFICATE-----
MIIB4TCCAYegAwIBAgIUMymutSrFYVkG03D1Izn0FVTlwK8wCgYIKoZIzj0EAwIw
LzEZMBcGA1UEAwwQQWNtZSBJbnRlcm5hbCBDQTESMBAGA1UECgwJQWNtZSBDb3Jw
MB4XDTI2MTIxNTE4MDYwMFoXDTQ2MDkwMTE4MDYwMFowNTEfMB0GA1UEAwwWYXBp
LmludGVybmFsLmFjbWUudGVzdDESMBAGA1UECgwJQWNtZSBDb3JwMFkwEwYHKoZI
zj0CAQYIKoZIzj0DAQcDQgAEDcMAtfrLDjk7Xrq6TAFXp7/Zb1wpXDWDGOa0U06/
Ia7ydKPmtQjSN9gP5Ljo6c1bd5hmuPBahymtHCiiTOxp6qN7MHkwLAYDVR0RBCUw
I4IWYXBpLmludGVybmFsLmFjbWUudGVzdIIJbG9jYWxob3N0MAkGA1UdEwQCMAAw
HQYDVR0OBBYEFPb8t4yQjytrUHYDmbKEEWZN41HoMB8GA1UdIwQYMBaAFCF6GqV6
0Nnb82bRJFKWNLFdN5wDMAoGCCqGSM49BAMCA0gAMEUCICF2/zWlCBDdZZwyGqJn
OlDXSe+f3fxkoUpO8POsPUzpAiEApNsfzMh7AT2o+03291OvCL/IdgauH52oynSe
5CWGLoA=
-----END CERTIFICATE-----
"""
    const val CA_PEM = """-----BEGIN CERTIFICATE-----
MIIBszCCAVmgAwIBAgIUAn3HL/dmkhjNdJjadBsDpKYjnhQwCgYIKoZIzj0EAwIw
LzEZMBcGA1UEAwwQQWNtZSBJbnRlcm5hbCBDQTESMBAGA1UECgwJQWNtZSBDb3Jw
MB4XDTI2MTIxNTE4MDU1OVoXDTQ2MTIxMDE4MDU1OVowLzEZMBcGA1UEAwwQQWNt
ZSBJbnRlcm5hbCBDQTESMBAGA1UECgwJQWNtZSBDb3JwMFkwEwYHKoZIzj0CAQYI
KoZIzj0DAQcDQgAEjGIN/NfIJNwN8Kgk+Iw5OORHU93riU4CQQxMK+KJeBqucCY6
MfsFbGlKiRy8YrG3iDerECrX+bK7HBL6F9X9FqNTMFEwHQYDVR0OBBYEFCF6GqV6
0Nnb82bRJFKWNLFdN5wDMB8GA1UdIwQYMBaAFCF6GqV60Nnb82bRJFKWNLFdN5wD
MA8GA1UdEwEB/wQFMAMBAf8wCgYIKoZIzj0EAwIDSAAwRQIgBcvWVsw2vrNVSoCf
kSSqIcT7vl+fJPAFExFdlXjhS28CIQChzT7gD9HYbEBCvhVshdgu4pVUzoOnzu25
Qd00BmglvA==
-----END CERTIFICATE-----
"""

    fun info(pem: String): CertInfo = lh.tls.CertUtil.info(lh.tls.CertUtil.parsePem(pem).first())
    val leaf: CertInfo by lazy { info(LEAF_PEM) }
    val ca: CertInfo by lazy { info(CA_PEM) }

    fun failure(reason: TlsFailureReason = TlsFailureReason.UNKNOWN_ISSUER, host: String = "api.internal.acme.test", port: Int = 8443): TlsFailure =
        TlsFailure(host, port, reason, listOf(leaf, ca), "PKIX path building failed: unable to find valid certification path to requested target")

    /** A made-up certificate for the pure view-model tests (no PEM needed there). */
    fun fakeCert(cn: String, selfSigned: Boolean = false): CertInfo = CertInfo(
        subject = "CN=$cn", issuer = if (selfSigned) "CN=$cn" else "CN=Test CA",
        notBefore = Instant.parse("2025-01-01T00:00:00Z"), notAfter = Instant.parse("2035-01-01T00:00:00Z"),
        sha256 = cn.hashCode().toUInt().toString(16).padStart(8, '0').repeat(8).chunked(2).joinToString(":").uppercase(),
        sans = listOf(cn), selfSigned = selfSigned, pem = "PEM($cn)",
    )
}

/** In-memory [TlsBackend] for view-model tests: files are plain text files named after the certificate, lists are maps. */
class FakeTlsBackend(private val dir: Path = Files.createTempDirectory("lh-tls-fake-")) : TlsBackend {
    var app = TlsConfig()
    val scopes = HashMap<TlsTarget, TlsConfig>()
    val known = HashMap<String, CertInfo>()
    val calls = ArrayList<String>()

    override fun appConfig(): TlsConfig = app
    override fun saveAppConfig(config: TlsConfig) { app = config; calls += "saveApp" }
    override fun scopeConfig(target: TlsTarget): TlsConfig = scopes[target] ?: TlsConfig()
    override fun saveScopeConfig(target: TlsTarget, config: TlsConfig) { scopes[target] = config; calls += "saveScope" }
    override fun certDir(target: TlsTarget): Path = when (target) {
        TlsTarget.App -> dir.resolve("app-certs")
        is TlsTarget.Collection -> target.root.resolve("certs")
        is TlsTarget.Folder -> target.root.resolve("certs")
    }
    override fun baseDir(target: TlsTarget): Path? = when (target) {
        TlsTarget.App -> null
        is TlsTarget.Collection -> target.root
        is TlsTarget.Folder -> target.root
    }
    override fun describe(refs: List<String>, base: Path?): List<TrustedCert> = refs.map { r ->
        known[r]?.let { TrustedCert(r, it) } ?: TrustedCert(r, null, "file not found")
    }
    override fun importFile(file: Path, destDir: Path): List<Path> {
        val text = Files.readString(file)
        require(text.startsWith("CERT ")) { "not a certificate file" }
        Files.createDirectories(destDir)
        val out = destDir.resolve(file.fileName.toString().substringBeforeLast('.') + ".pem")
        Files.writeString(out, text)
        return listOf(out)
    }
    private fun config(t: TlsTarget) = if (t is TlsTarget.App) app else scopeConfig(t)
    private fun save(t: TlsTarget, c: TlsConfig) { if (t is TlsTarget.App) app = c else scopes[t] = c }
    override fun addCertificate(cert: CertInfo, target: TlsTarget): String {
        val ref = "certs/" + cert.subject.removePrefix("CN=") + ".pem"
        known[ref] = cert
        val c = config(target)
        if (ref !in c.trustedCerts) save(target, c.copy(trustedCerts = c.trustedCerts + ref))
        calls += "add"
        return ref
    }
    override fun removeCertificate(ref: String, target: TlsTarget) { val c = config(target); save(target, c.copy(trustedCerts = c.trustedCerts - ref)); calls += "remove" }
}

/** Fails on certificate trust for the first [failures] sends (as a server with a private CA would), then answers 200. */
class TlsFailingEngine(private val failure: TlsFailure = TlsFixtures.failure(), failures: Int = 1) : ProtocolEngine {
    override val id = "http"
    override val capabilities = emptySet<Capability>()
    private val left = AtomicInteger(failures)
    val sent = AtomicInteger()
    private val ok = FakeEngine()

    override fun execute(request: ResolvedRequest): Flow<ExecEvent> {
        sent.incrementAndGet()
        if (left.getAndDecrement() <= 0) return ok.execute(request)
        return flow {
            emit(ExecEvent.Started(request.request.name))
            emit(ExecEvent.Failed(failure.message, null, failure))
        }
    }
}
