package lh.app.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import lh.app.vm.AppController
import lh.app.vm.ProxyForm
import lh.net.ProxyKind
import lh.net.ProxyMode
import lh.netcfg.ProxyOutcome
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JRadioButton
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.SwingUtilities

/**
 * Preferences > Proxy: none / system / manual (HTTP, SOCKS5, SOCKS4) / PAC script, the no-proxy list, and a Test tool that shows which
 * route a URL would take (and why) and really connects through it, off the UI thread.
 */
class ProxyPrefsPanel(private val controller: AppController) : JPanel(BorderLayout()) {
    private val prefs = controller.proxy
    private val none = radio("proxy-mode-none", "No proxy: connect directly")
    private val system = radio("proxy-mode-system", "System: operating-system settings, then HTTPS_PROXY / HTTP_PROXY / ALL_PROXY / NO_PROXY")
    private val manual = radio("proxy-mode-manual", "Manual proxy")
    private val pac = radio("proxy-mode-pac", "Automatic configuration script (PAC)")

    private val kind = JComboBox(arrayOf("HTTP", "SOCKS5", "SOCKS4")).apply { name = "proxy-kind" }
    private val host = JTextField(22).apply { name = "proxy-host" }
    private val port = JTextField(6).apply { name = "proxy-port" }
    private val user = JTextField(14).apply { name = "proxy-user" }
    private val password = JPasswordField(14).apply { name = "proxy-password"; toolTipText = "Kept in the app's secret store, never in proxy.yaml" }
    private val noProxy = JTextArea(3, 30).apply { name = "proxy-no-proxy"; toolTipText = "One entry per line or comma separated: example.com, .example.com, *.example.com, 10.0.0.0/8, <local>, localhost, host:port, *" }
    private val pacSource = JTextField(24).apply { name = "proxy-pac-source"; putClientProperty("JTextField.placeholderText", "https://example.com/proxy.pac or a file") }
    private val browse = JButton("Browse…").apply { name = "proxy-pac-browse" }
    private val detect = JButton("Detect").apply { name = "proxy-pac-detect"; toolTipText = "Read the script address from the system's proxy settings" }
    private val systemPac = JLabel(" ").apply { name = "proxy-system-pac"; foreground = Themes.muted() }
    private val reload = JButton("Reload").apply { name = "proxy-pac-reload"; toolTipText = "Download or read the script again now" }
    private val pacDirect = JCheckBox("Connect directly when the PAC script fails").apply { name = "proxy-pac-direct"; toolTipText = "Off (default): requests fail with a proxy error, so a broken script never silently bypasses a corporate proxy" }
    private val pacRefresh = JTextField("60", 4).apply { name = "proxy-pac-refresh" }
    private val pacUser = JTextField(14).apply { name = "proxy-pac-user" }
    private val pacPassword = JPasswordField(14).apply { name = "proxy-pac-password" }
    private val pacStatus = JLabel(" ").apply { name = "proxy-pac-status"; foreground = Themes.muted() }

    private val apply = JButton("Apply").apply { name = "proxy-apply" }
    private val status = JLabel(" ").apply { name = "proxy-status" }
    private val testUrl = JTextField("https://example.com", 28).apply { name = "proxy-test-url" }
    private val testRun = JButton("Test").apply { name = "proxy-test-run"; toolTipText = "Decide the route for this address with the settings above and connect through it" }
    private val testCancel = JButton("Cancel").apply { name = "proxy-test-cancel"; isEnabled = false }
    private val testResult = JTextArea(6, 50).apply { name = "proxy-test-result"; isEditable = false; lineWrap = true; wrapStyleWord = true; font = Themes.monospace(12) }
    private var testJob: Job? = null
    private var testCancelFlag = AtomicBoolean(false)

    private fun radio(n: String, t: String) = JRadioButton(t).apply { name = n }

    init {
        ButtonGroup().apply { listOf(none, system, manual, pac).forEach(::add) }
        val body = Box.createVerticalBox()
        fun <T : javax.swing.JComponent> left(c: T) = c.apply { alignmentX = Component.LEFT_ALIGNMENT }
        body.add(left(row(none))); body.add(left(row(system)))
        body.add(left(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { border = BorderFactory.createEmptyBorder(0, 24, 4, 0); add(systemPac) }))
        body.add(left(row(manual)))
        body.add(left(grid("Type" to kind, "Host" to host, "Port" to port).also { it.border = BorderFactory.createEmptyBorder(0, 24, 0, 0) }))
        body.add(left(grid("User" to user, "Password" to password).also { it.border = BorderFactory.createEmptyBorder(0, 24, 4, 0) }))
        body.add(left(row(pac)))
        body.add(left(JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply {
            border = BorderFactory.createEmptyBorder(0, 24, 0, 0)
            add(JLabel("Script URL or file")); add(pacSource); add(browse); add(detect); add(reload)
        }))
        body.add(left(JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply {
            border = BorderFactory.createEmptyBorder(0, 24, 0, 0)
            add(JLabel("Proxy login")); add(pacUser); add(pacPassword); add(JLabel("  Refresh every")); add(pacRefresh); add(JLabel("min"))
        }))
        body.add(left(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { border = BorderFactory.createEmptyBorder(0, 24, 0, 0); add(pacDirect) }))
        body.add(left(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { border = BorderFactory.createEmptyBorder(0, 24, 4, 0); add(pacStatus) }))
        body.add(left(JPanel(BorderLayout(6, 0)).apply {
            border = BorderFactory.createEmptyBorder(6, 0, 4, 0)
            add(JLabel("No proxy for"), BorderLayout.WEST); add(JScrollPane(noProxy), BorderLayout.CENTER)
        }))
        body.add(left(JLabel("Applies to manual, PAC and system modes. Loopback (localhost, 127.x, ::1) is never proxied in system mode.").apply { foreground = Themes.muted() }))
        body.add(left(JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply { add(apply); add(status) }))
        body.add(left(JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply {
            border = BorderFactory.createTitledBorder("Test")
            add(JLabel("Address")); add(testUrl); add(testRun); add(testCancel)
        }))
        body.add(left(JPanel(BorderLayout()).apply { add(JScrollPane(testResult), BorderLayout.CENTER) }))
        border = BorderFactory.createEmptyBorder(10, 14, 10, 14)
        add(JScrollPane(body).apply { border = null }, BorderLayout.CENTER)

        load(ProxyForm.of(prefs.settings.value))
        listOf(none, system, manual, pac).forEach { it.addActionListener { enableFields() } }
        apply.addActionListener { applyNow() }
        browse.addActionListener {
            FileDialogs.openFile(this, FilePurpose.PAC_FILE, "PAC script", listOf(FileTypeFilter("PAC scripts", "pac", "js", "dat")),
                pacSource.text.trim().takeIf { it.isNotEmpty() && "://" !in it }?.let { runCatching { Path.of(it) }.getOrNull() })?.let { pacSource.text = it.toAbsolutePath().toString() }
        }
        reload.addActionListener { reloadPac() }
        detect.addActionListener { runDetect() }
        testRun.addActionListener { runTest() }
        testCancel.addActionListener { testCancelFlag.set(true); testJob?.cancel() }
        enableFields()
        refreshSystemPac()
    }

    private fun row(c: JRadioButton) = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2)).apply { add(c) }
    private fun grid(vararg fields: Pair<String, Component>) = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply { fields.forEach { (l, c) -> add(JLabel(l)); add(c) } }

    fun form(): ProxyForm = ProxyForm(
        mode = when { none.isSelected -> ProxyMode.NONE; manual.isSelected -> ProxyMode.MANUAL; pac.isSelected -> ProxyMode.PAC; else -> ProxyMode.SYSTEM },
        kind = ProxyKind.entries[kind.selectedIndex.coerceAtLeast(0)], host = host.text, port = port.text, user = user.text, password = String(password.password),
        noProxy = noProxy.text, pacSource = pacSource.text, pacUser = pacUser.text, pacPassword = String(pacPassword.password), pacDirectOnFailure = pacDirect.isSelected,
        pacRefreshMinutes = pacRefresh.text,
    )

    private fun load(f: ProxyForm) {
        when (f.mode) { ProxyMode.NONE -> none; ProxyMode.SYSTEM -> system; ProxyMode.MANUAL -> manual; ProxyMode.PAC -> pac }.isSelected = true
        kind.selectedIndex = f.kind.ordinal; host.text = f.host; port.text = f.port; user.text = f.user; password.text = f.password
        noProxy.text = f.noProxy; pacSource.text = f.pacSource; pacUser.text = f.pacUser; pacPassword.text = f.pacPassword; pacDirect.isSelected = f.pacDirectOnFailure; pacRefresh.text = f.pacRefreshMinutes
    }

    private fun enableFields() {
        val m = manual.isSelected; val p = pac.isSelected
        listOf<Component>(kind, host, port, user, password).forEach { it.isEnabled = m }
        listOf<Component>(pacSource, browse, reload, pacDirect, pacRefresh, pacUser, pacPassword).forEach { it.isEnabled = p }
        noProxy.isEnabled = m || p || system.isSelected
    }

    private fun applyNow(): Boolean {
        val f = form()
        f.validate()?.let { status.foreground = Themes.statusColor(500); status.text = it; return false }
        prefs.save(f.toSettings())
        status.foreground = Themes.muted()
        status.text = if (prefs.passwordNotPersisted) "Applied. No secret store is available, so the password is kept only until the app closes." else "Applied."
        return true
    }

    /** The one-line note under System: filled off the event thread, empty when the system names no script. */
    private fun refreshSystemPac() {
        controller.scope.launch(Dispatchers.IO) {
            val i = prefs.detectSystemPac()
            val text = i.url?.let { "The system settings name a PAC script: ${lh.netcfg.SystemPacService.mask(it)}. System mode uses it." } ?: ""
            SwingUtilities.invokeLater { systemPac.text = text.ifEmpty { " " } }
        }
    }

    private fun runDetect() {
        detect.isEnabled = false
        pacStatus.text = "Reading the system settings…"
        controller.scope.launch(Dispatchers.IO) {
            val i = prefs.detectSystemPac()
            SwingUtilities.invokeLater {
                detect.isEnabled = true
                val url = i.url
                if (url != null) {
                    pacSource.text = url; pac.isSelected = true; enableFields()
                    pacStatus.text = "Found in ${i.origin}: ${lh.netcfg.SystemPacService.mask(url)}. Apply to use it."
                } else if (i.autoDiscover) {
                    pacStatus.text = "The system is set to find the proxy automatically (WPAD), which Lighthouse does not do. Enter the script address."
                } else {
                    pacStatus.text = "The system settings name no PAC script."
                }
                systemPac.text = (url?.let { "The system settings name a PAC script: ${lh.netcfg.SystemPacService.mask(it)}. System mode uses it." } ?: "").ifEmpty { " " }
            }
        }
    }

    private fun reloadPac() {
        if (!applyNow()) return
        pacStatus.text = "Loading…"
        controller.scope.launch(Dispatchers.IO) { val msg = prefs.reloadPac(); SwingUtilities.invokeLater { pacStatus.text = "PAC script: $msg" } }
    }

    private fun runTest() {
        val f = form()
        f.validate()?.let { testResult.text = it; return }
        val url = testUrl.text.trim()
        testResult.text = "Testing $url …"
        testRun.isEnabled = false; testCancel.isEnabled = true
        testCancelFlag = AtomicBoolean(false)
        val flag = testCancelFlag
        testJob = controller.scope.launch(Dispatchers.IO) {
            val text = try {
                val r = prefs.test(url, f.toSettings(), flag)
                lh.netcfg.ProxyCli.mask(r.render()) + when (r.outcome) {
                    ProxyOutcome.PROXY_AUTH_REQUIRED -> "\nOpen the login fields above and try again."
                    else -> ""
                }
            } catch (e: kotlinx.coroutines.CancellationException) { "Cancelled." } catch (e: Exception) { "Test failed: ${e.message}" }
            SwingUtilities.invokeLater { testResult.text = text; testRun.isEnabled = true; testCancel.isEnabled = false }
        }
    }
}
