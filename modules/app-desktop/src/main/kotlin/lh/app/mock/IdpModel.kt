package lh.app.mock

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import lh.idp.IdpConfig
import lh.idp.IdpRequest
import lh.idp.MockIdp
import java.nio.file.Files
import java.nio.file.Path

data class IdpDevice(val userCode: String, val clientId: String, val scope: String, val status: String)

data class IdpState(
    val running: Boolean = false,
    val baseUrl: String? = null,
    /** label → URL, in display order. */
    val endpoints: List<Pair<String, String>> = emptyList(),
    val clients: List<String> = emptyList(),
    val users: List<String> = emptyList(),
    val autoApprove: Boolean = false,
    val requests: List<IdpRequest> = emptyList(),
    val devices: List<IdpDevice> = emptyList(),
    val message: String? = null,
)

/**
 * The mock OAuth/OIDC provider inside the desktop app (FR-MOCK-IDP): start from a config file (or the defaults), stop,
 * endpoints, request log and pending device approvals. Plain Kotlin: no Swing; [refresh] is called by the panel's timer.
 */
class IdpModel(private val starter: (IdpConfig) -> MockIdp = { MockIdp.start(it) }) : AutoCloseable {
    private var idp: MockIdp? = null
    private val _state = MutableStateFlow(IdpState())
    val state: StateFlow<IdpState> = _state

    val running: Boolean get() = idp != null

    /** [configFile] null or blank = built-in defaults. [port] overrides the file (0 = free port). */
    @Synchronized fun start(configFile: Path?, port: Int? = null): Boolean {
        if (idp != null) { _state.value = _state.value.copy(message = "The mock IdP is already running."); return false }
        return try {
            var cfg = if (configFile == null) IdpConfig() else {
                require(Files.isRegularFile(configFile)) { "Config file not found: $configFile" }
                IdpConfig.load(configFile)
            }
            if (port != null) cfg = cfg.copy(port = port)
            idp = starter(cfg)
            refresh("Started at ${idp!!.baseUrl}")
            true
        } catch (e: Exception) {
            _state.value = IdpState(message = "Cannot start the mock IdP: ${e.message?.lineSequence()?.firstOrNull() ?: e.javaClass.simpleName}")
            false
        }
    }

    @Synchronized fun stop() {
        val i = idp ?: return
        idp = null
        runCatching { i.close() }
        _state.value = IdpState(message = "Stopped. Tokens it issued are no longer valid.")
    }

    @Synchronized fun refresh(message: String? = _state.value.message) {
        val i = idp ?: return
        val e = i.endpoints
        _state.value = IdpState(
            running = true, baseUrl = i.baseUrl,
            endpoints = listOf(
                "Issuer" to e.issuer, "Discovery" to e.discovery, "Authorization" to e.authorization, "Token" to e.token, "UserInfo" to e.userinfo, "JWKS" to e.jwks,
                "Introspection" to e.introspection, "Revocation" to e.revocation, "End session" to e.endSession,
                "Device authorization" to e.deviceAuthorization, "Device verification" to e.deviceVerification,
            ),
            clients = i.config.clients.map { it.id },
            users = i.config.users.map { it.username },
            autoApprove = i.config.autoApprove,
            requests = i.requests,
            devices = i.devices().map { IdpDevice(it.userCode, it.clientId, it.scope.joinToString(" "), it.status.toString().lowercase()) },
            message = message,
        )
    }

    @Synchronized fun approve(userCode: String, username: String? = null): Boolean {
        val ok = idp?.approveDevice(userCode, username) == true
        refresh(if (ok) "Approved $userCode" else "No pending device with code $userCode (or no user to approve as)")
        return ok
    }

    @Synchronized fun deny(userCode: String): Boolean {
        val ok = idp?.denyDevice(userCode) == true
        refresh(if (ok) "Denied $userCode" else "No pending device with code $userCode")
        return ok
    }

    override fun close() = stop()
}
