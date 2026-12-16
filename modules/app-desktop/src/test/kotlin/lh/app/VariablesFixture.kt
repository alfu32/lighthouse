package lh.app

import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.RequestTabModel
import lh.app.vm.SettingsStore
import lh.app.vm.ThemeMode
import lh.model.Environment
import lh.model.KeyValue
import lh.vars.Scope
import java.nio.file.Path
import javax.swing.SwingUtilities

/** A collection with variables in every scope, shared by the Variables tab's GUI test and its screenshot tool. */
class VariablesFixture(val home: Path, val dark: Boolean = false, val width: Int = 1280, val height: Int = 800) {
    val controller: AppController = AppController(
        settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")), engine = FakeEngine(),
        cipher = null, recentsFile = home.resolve("recent.json"), oauthStore = lh.auth.InMemoryTokenStore(),
    )
    val root: Path = home.resolve("shop")
    lateinit var tab: RequestTabModel
    lateinit var frame: MainFrame

    fun populate(freshHome: Boolean = true) {
        val ws = controller.workspace
        if (freshHome) {
            ws.createCollection(root, "Shop API")
            ws.repo.saveConfig(root, ws.collection(root)!!.loaded.config.copy(vars = listOf(
                KeyValue("host", "https://shop.example.com"), KeyValue("tenant", "acme"), KeyValue("apiKey", "sk_live_51Hx0", secret = true),
            )))
            val orders = ws.createFolder(root, "", "orders")
            ws.repo.saveFolderMeta(root, orders, ws.repo.loadFolderMeta(root, orders).copy(vars = listOf(KeyValue("tenant", "acme-orders"), KeyValue("pageSize", "50"))))
            ws.reload(root)
            ws.envRepo.save(root, Environment("staging", listOf(KeyValue("host", "https://staging.shop.example.com"), KeyValue("base", "{{host}}/v2"))))
            ws.refreshEnvironments(root)
            val item = ws.createRequest(root, orders, "List orders", "GET", "{{base}}/tenants/{{tenant}}/orders?size={{pageSize}}&page={{page}}")
            ws.saveRequest(root, item.path, item.request.copy(vars = listOf(KeyValue("pageSize", "10"))))
            controller.globals.replaceAll(listOf(KeyValue("host", "http://localhost:8080"), KeyValue("team", "payments"), KeyValue("signingKey", "", secret = true, enabled = false)))
        } else ws.open(root)
        ws.setActiveEnvironment(root, "staging")
        controller.sessionVars.put(Scope.RUNTIME, "accessToken", "eyJhbGciOiJIUzI1NiJ9.demo", "post-response script of Login")
        controller.sessionVars.put(Scope.RUNTIME, "orderId", "o-1042", "post-response script of Create order")
        val path = ws.repo.let { controller.workspace.collection(root)!!.loaded.requests().first().path }
        tab = controller.openRequest(root, path, preview = false)!!
    }

    fun show(): MainFrame {
        SwingUtilities.invokeAndWait {
            Themes.apply(if (dark) ThemeMode.DARK else ThemeMode.LIGHT)
            frame = MainFrame(controller); frame.setBounds(0, 0, width, height); frame.isVisible = true; frame.toFront()
        }
        return frame
    }
}
