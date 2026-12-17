package lh.app.vm

import lh.net.ProxyKind
import lh.net.ProxyMode
import lh.net.ProxySettings

/** The editable text form of [ProxySettings] (no Swing): parsing and validation live here so they are testable. */
data class ProxyForm(
    val mode: ProxyMode = ProxyMode.SYSTEM,
    val kind: ProxyKind = ProxyKind.HTTP,
    val host: String = "",
    val port: String = "",
    val user: String = "",
    val password: String = "",
    val noProxy: String = "",
    val pacSource: String = "",
    val pacUser: String = "",
    val pacPassword: String = "",
    val pacDirectOnFailure: Boolean = false,
    val pacRefreshMinutes: String = "60",
) {
    /** A problem the user must fix before the settings can be applied, or null. */
    fun validate(): String? = when (mode) {
        ProxyMode.MANUAL -> when {
            host.isBlank() -> "Enter the proxy host."
            port.trim().toIntOrNull()?.let { it in 1..65535 } != true -> "The port must be a number between 1 and 65535."
            else -> null
        }
        ProxyMode.PAC -> if (pacSource.isBlank()) "Enter the address or file of the PAC script." else if (pacRefreshMinutes.trim().toIntOrNull()?.let { it >= 1 } != true) "The refresh interval must be a whole number of minutes (1 or more)." else null
        else -> null
    }

    fun toSettings(): ProxySettings = ProxySettings(
        mode = mode, kind = kind, host = host.trim(), port = port.trim().toIntOrNull() ?: 0,
        user = user.trim().ifEmpty { null }, password = password.ifEmpty { null },
        noProxy = noProxy.split('\n', ',', ';').map { it.trim() }.filter { it.isNotEmpty() },
        pacSource = pacSource.trim().ifEmpty { null }, pacUser = pacUser.trim().ifEmpty { null }, pacPassword = pacPassword.ifEmpty { null },
        pacDirectOnFailure = pacDirectOnFailure, pacRefreshMinutes = pacRefreshMinutes.trim().toIntOrNull() ?: 60,
    )

    companion object {
        fun of(s: ProxySettings) = ProxyForm(
            s.mode, s.kind, s.host, if (s.port > 0) s.port.toString() else "", s.user.orEmpty(), s.password.orEmpty(), s.noProxy.joinToString("\n"),
            s.pacSource.orEmpty(), s.pacUser.orEmpty(), s.pacPassword.orEmpty(), s.pacDirectOnFailure, s.pacRefreshMinutes.toString(),
        )
    }
}
