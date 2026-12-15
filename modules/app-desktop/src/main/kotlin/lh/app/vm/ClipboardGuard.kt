package lh.app.vm

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** The system clipboard as far as the guard needs it; Swing code provides the real one, tests a fake. */
interface ClipboardPort {
    fun get(): String?
    fun set(text: String)
    fun clear()
}

/**
 * Copies secrets to the clipboard and wipes them again after [delayMs]. The wipe only happens when the clipboard still holds
 * what we put there, so something the user copied in the meantime is never destroyed.
 */
class ClipboardGuard(@Volatile var port: ClipboardPort, var delayMs: Long = 20_000) : AutoCloseable {
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lh-clipboard-guard").apply { isDaemon = true } }
    private var pending: ScheduledFuture<*>? = null
    private var copied: String? = null

    /** Last time a value was cleared by the guard (or `null`); lets the UI show "clipboard cleared". */
    @Volatile var onCleared: (() -> Unit)? = null

    @Synchronized fun copySecret(value: String) {
        pending?.cancel(false)
        port.set(value)
        copied = value
        if (delayMs > 0) pending = scheduler.schedule({ clearNow() }, delayMs, TimeUnit.MILLISECONDS)
    }

    /** Clears the clipboard now if it still contains the value we copied. Returns true when something was cleared. */
    @Synchronized fun clearNow(): Boolean {
        val mine = copied ?: return false
        copied = null
        pending?.cancel(false); pending = null
        val cleared = runCatching { if (port.get() == mine) { port.clear(); true } else false }.getOrDefault(false)
        if (cleared) onCleared?.invoke()
        return cleared
    }

    override fun close() { clearNow(); scheduler.shutdownNow() }
}

/** In-process clipboard for headless use and tests. */
class MemoryClipboard : ClipboardPort {
    @Volatile private var text: String? = null
    override fun get(): String? = text
    override fun set(text: String) { this.text = text }
    override fun clear() { text = null }
}
