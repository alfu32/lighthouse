package lh.app.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import lh.app.vm.AppController
import lh.app.vm.KeePassSession
import lh.app.vm.KpUnlockResult
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.nio.file.Path
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JProgressBar
import javax.swing.JTextField
import javax.swing.SwingUtilities

/**
 * Master-password prompt (FR-ENV-09). The password lives only in the field and in a char array that is zeroed right after the
 * unlock attempt; it is never written to settings, logs or disk.
 */
class UnlockDialog(owner: java.awt.Window?, private val controller: AppController, private val session: KeePassSession, private val onDone: (Boolean) -> Unit = {}) :
    JDialog(owner, "Unlock KeePass", ModalityType.APPLICATION_MODAL) {

    private val password = JPasswordField(28)
    private val keyFile = JTextField(session.keyFile?.toString().orEmpty(), 28)
    private val error = JLabel(" ")
    private val progress = JProgressBar().apply { isIndeterminate = true; isVisible = false }
    private val unlockBtn = JButton("Unlock")
    private val cancelBtn = JButton("Cancel")
    var unlocked = false
        private set

    init {
        val form = JPanel(GridBagLayout()).apply { border = BorderFactory.createEmptyBorder(14, 16, 6, 16) }
        fun row(y: Int, label: String, c: Component, extra: Component? = null) {
            form.add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(4, 0, 4, 8) })
            form.add(c, GridBagConstraints().apply { gridx = 1; gridy = y; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; insets = Insets(4, 0, 4, 4) })
            extra?.let { form.add(it, GridBagConstraints().apply { gridx = 2; gridy = y; insets = Insets(4, 0, 4, 0) }) }
        }
        form.add(JLabel("<html><b>${session.database.fileName}</b><br><span style='color:gray'>${session.database.parent ?: ""}</span></html>"),
            GridBagConstraints().apply { gridx = 0; gridy = 0; gridwidth = 3; anchor = GridBagConstraints.WEST; insets = Insets(0, 0, 8, 0) })
        row(1, "Master password", password)
        row(2, "Key file (optional)", keyFile, JButton("…").apply { addActionListener { chooseKey() } })
        form.add(JLabel("<html><span style='color:gray'>Used once to unlock; never stored. The database locks again after ${controller.settings.value.keepassIdleMinutes} min idle.</span></html>"),
            GridBagConstraints().apply { gridx = 0; gridy = 3; gridwidth = 3; anchor = GridBagConstraints.WEST; insets = Insets(6, 0, 2, 0) })
        error.foreground = Themes.statusColor(500)
        form.add(error, GridBagConstraints().apply { gridx = 0; gridy = 4; gridwidth = 3; anchor = GridBagConstraints.WEST })
        form.add(progress, GridBagConstraints().apply { gridx = 0; gridy = 5; gridwidth = 3; fill = GridBagConstraints.HORIZONTAL })

        val buttons = JPanel(FlowLayout(FlowLayout.RIGHT)).apply { add(cancelBtn); add(unlockBtn) }
        contentPane.add(form, BorderLayout.CENTER)
        contentPane.add(buttons, BorderLayout.SOUTH)
        rootPane.defaultButton = unlockBtn
        unlockBtn.addActionListener { attempt() }
        cancelBtn.addActionListener { close(false) }
        defaultCloseOperation = DISPOSE_ON_CLOSE
        pack(); minimumSize = Dimension(480, size.height)
        setLocationRelativeTo(owner)
        addWindowListener(object : java.awt.event.WindowAdapter() { override fun windowOpened(e: java.awt.event.WindowEvent) { password.requestFocusInWindow() } })
    }

    private fun chooseKey() {
        FileDialogs.openFile(this, FilePurpose.KEEPASS_KEY, "Key file", initial = keyFile.text.trim().takeIf { it.isNotEmpty() }?.let { runCatching { Path.of(it) }.getOrNull() })?.let { keyFile.text = it.toAbsolutePath().toString() }
    }

    private fun attempt() {
        val pw = password.password
        val key = keyFile.text.trim().takeIf { it.isNotEmpty() }?.let(Path::of)
        if (pw.isEmpty() && key == null) { error.text = "Enter the master password or choose a key file."; return }
        password.text = ""
        busy(true)
        controller.scope.launch {
            // key derivation (Argon2/AES-KDF) can take a second or two: never on the event thread
            val result = withContext(Dispatchers.Default) { session.unlock(if (pw.isEmpty()) null else pw, key) }
            withContext(Edt) {
                busy(false)
                when (result) {
                    KpUnlockResult.Ok -> close(true)
                    KpUnlockResult.WrongCredentials -> { error.text = "Wrong password or key file."; password.requestFocusInWindow() }
                    is KpUnlockResult.Failed -> error.text = result.message.take(160)
                }
            }
        }
    }

    private fun busy(b: Boolean) {
        progress.isVisible = b; unlockBtn.isEnabled = !b; password.isEnabled = !b; keyFile.isEnabled = !b
        if (b) error.text = " "
    }

    private fun close(ok: Boolean) { unlocked = ok; dispose(); onDone(ok) }

    companion object {
        /** Shows the dialog modally; true when the database is unlocked afterwards. */
        fun ask(owner: java.awt.Window?, controller: AppController, session: KeePassSession): Boolean {
            if (!session.isLocked) return true
            val d = UnlockDialog(owner, controller, session)
            d.isVisible = true
            return d.unlocked
        }
    }
}

/** Chooses the .kdbx (and optional key file) for a workspace. Paths only. */
object BindDatabaseDialog {
    fun ask(owner: Component?, current: lh.app.vm.KeePassBinding?): Pair<Path, Path?>? {
        val db = JTextField(current?.database.orEmpty(), 34)
        val key = JTextField(current?.keyFile.orEmpty(), 34)
        fun browse(field: JTextField, purpose: FilePurpose, filter: FileTypeFilter?) {
            val start = field.text.trim().takeIf { it.isNotEmpty() }?.let { runCatching { Path.of(it) }.getOrNull() }
            FileDialogs.openFile(owner, purpose, if (purpose == FilePurpose.KEEPASS_DB) "KeePass database" else "Key file", listOfNotNull(filter), start)?.let { field.text = it.toAbsolutePath().toString() }
        }
        val form = JPanel(GridBagLayout())
        fun row(y: Int, label: String, f: JTextField, purpose: FilePurpose, filter: FileTypeFilter?) {
            form.add(JLabel(label), GridBagConstraints().apply { gridx = 0; gridy = y; anchor = GridBagConstraints.WEST; insets = Insets(3, 0, 3, 8) })
            form.add(f, GridBagConstraints().apply { gridx = 1; gridy = y; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL })
            form.add(JButton("…").apply { addActionListener { browse(f, purpose, filter) } }, GridBagConstraints().apply { gridx = 2; gridy = y; insets = Insets(0, 4, 0, 0) })
        }
        row(0, "Database (.kdbx)", db, FilePurpose.KEEPASS_DB, FileTypeFilter("KeePass databases", "kdbx"))
        row(1, "Key file (optional)", key, FilePurpose.KEEPASS_KEY, null)
        form.add(JLabel("<html><span style='color:gray'>Only the paths are remembered for this workspace. The master password is never saved.</span></html>"),
            GridBagConstraints().apply { gridx = 0; gridy = 2; gridwidth = 3; anchor = GridBagConstraints.WEST; insets = Insets(8, 0, 0, 0) })
        val ok = javax.swing.JOptionPane.showConfirmDialog(owner, form, "KeePass database for this workspace", javax.swing.JOptionPane.OK_CANCEL_OPTION, javax.swing.JOptionPane.PLAIN_MESSAGE)
        if (ok != javax.swing.JOptionPane.OK_OPTION) return null
        val d = db.text.trim().takeIf { it.isNotEmpty() } ?: return null
        return Path.of(d) to key.text.trim().takeIf { it.isNotEmpty() }?.let(Path::of)
    }
}
