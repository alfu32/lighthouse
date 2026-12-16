package lh.app

import lh.app.ui.EditorSpot
import lh.app.ui.Themes
import lh.app.vm.ThemeMode
import lh.editor.CodeEditor
import lh.editor.EditorPane
import lh.editor.Languages
import java.awt.BorderLayout
import java.awt.GridLayout
import java.awt.Rectangle
import java.awt.Robot
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.BorderFactory
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

private val yamlSample = """
# order service
name: orders
version: 1.4
enabled: true
servers:
- host: a.example.com
  port: 80
  tags: [blue, "eu-west"]
- host: b.example.com
  port: 443
  meta: {k: v,
         z: 1}
script: |
  echo "deploy: ${'$'}HOME"
  exit 0
---
second: document
""".trimIndent()

private val xmlSample = """
<?xml version="1.0" encoding="UTF-8"?>
<soap:Envelope xmlns:soap="urn:soap"
    xmlns:a="urn:orders">
  <!-- one order
       for the shop -->
  <soap:Body>
    <a:GetOrder id="42" expand='items'>
      <a:note>Tom &amp; Jerry</a:note>
      <a:items><a:item sku="A-1"/><a:item sku="B-2"/></a:items>
      <![CDATA[ <raw>kept as text</raw> ]]>
    </a:GetOrder>
  </soap:Body>
</soap:Envelope>
""".trimIndent()

private val httpSample = """
POST /orders?source=web HTTP/1.1
Host: shop.example.com
Content-Type: application/json
Authorization: Bearer {{token}}

{
  "sku": "A-100",
  "qty": 2,
  "gift": null
}

HTTP/1.1 201 Created
Content-Type: application/xml
Location: /orders/42

<order id="42">
  <status>created</status>
</order>
""".trimIndent()

private val curlSample = """
curl -X POST 'https://shop.example.com/orders?source=web' \
  -H "Content-Type: application/json" \
  --data-raw '{
  "sku": "A-100",
  "qty": 2
}' # create
""".trimIndent()

private val pythonSample = """
import requests

# create an order
resp = requests.post(
    "https://shop.example.com/orders",
    json={"sku": "A-100", "qty": 2},
    timeout=30.0,
)
print(resp.status_code, '''first
second''')
""".trimIndent()

private val kotlinSample = """
@Serializable data class Order(val sku: String, val qty: Int = 1)

suspend fun create(client: HttpClient): HttpResponse =
    client.post("https://shop.example.com/orders") {
        contentType(ContentType.Application.Json)
        setBody(Order("A-100", 2)) // body
    }
""".trimIndent()

private val hclSample = """
resource "aws_s3_bucket" "orders" {
  bucket = "orders-${'$'}{var.env}"
  count  = 2
  tags = {
    Name = "orders"
  }
}
""".trimIndent()

/**
 * Manual tool: renders editors with several languages, folded and unfolded. Args: dir [dark]. Writes lang-yaml-fold.png, lang-xml-fold.png,
 * lang-http.png and lang-snippet.png.
 *   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:languageShots
 */
fun main(args: Array<String>) {
    val dir = Path.of(args.getOrElse(0) { "." })
    val dark = args.getOrNull(1) == "dark"
    val suffix = if (dark) "-dark" else ""
    Files.createDirectories(dir)
    val home = Files.createTempDirectory("lh-lang-shot-")
    System.setProperty("lh.home", home.toString())
    SwingUtilities.invokeAndWait { Themes.apply(if (dark) ThemeMode.DARK else ThemeMode.LIGHT) }

    fun editor(title: String, text: String, lang: String, fold: (CodeEditor) -> Unit = {}): JPanel {
        lateinit var panel: JPanel
        SwingUtilities.invokeAndWait {
            val e = Themes.newEditor(lang, readOnly = true)
            e.openReadOnly(text, lang)
            fold(e)
            panel = JPanel(BorderLayout()).apply { border = BorderFactory.createTitledBorder(title); add(EditorPane(e)) }
        }
        return panel
    }

    fun shot(name: String, w: Int, h: Int, rows: Int, cols: Int, vararg panels: JPanel) {
        lateinit var frame: JFrame
        SwingUtilities.invokeAndWait {
            frame = JFrame(name).apply {
                contentPane.layout = GridLayout(rows, cols, 8, 8)
                (contentPane as JPanel).border = BorderFactory.createEmptyBorder(8, 8, 8, 8)
                panels.forEach { contentPane.add(it) }
                setSize(w, h); setLocation(0, 0); isVisible = true
            }
        }
        Thread.sleep(1500)
        val img = Robot().createScreenCapture(Rectangle(frame.x, frame.y, frame.width, frame.height))
        ImageIO.write(img, "png", dir.resolve("$name$suffix.png").toFile())
        println("wrote ${dir.resolve("$name$suffix.png")}")
        SwingUtilities.invokeAndWait { frame.dispose() }
    }

    fun foldAllTop(e: CodeEditor, lines: List<Int>) = lines.forEach { e.setFolded(it, true) }
    shot("lang-yaml-fold", 1200, 520, 1, 2,
        editor("YAML, unfolded", yamlSample, Languages.YAML),
        editor("YAML, folded (both servers items, the script block scalar)", yamlSample, Languages.YAML) { foldAllTop(it, listOf(5, 8, 12)) })
    shot("lang-xml-fold", 1200, 520, 1, 2,
        editor("XML, unfolded", xmlSample, Languages.XML),
        editor("XML, folded (multi-line root tag kept, Body, comment)", xmlSample, Languages.XML) { foldAllTop(it, listOf(3, 5)); it.setFolded(1, false) })
    shot("lang-http", 1200, 560, 1, 2,
        editor("HTTP message (JSON request body, XML response body)", httpSample, Languages.HTTP),
        editor("HTTP message, headers and bodies folded", httpSample, Languages.HTTP) { foldAllTop(it, listOf(0, 4, 11, 14)) })
    shot("lang-snippet", 1300, 760, 2, 2,
        editor("curl (shell)", curlSample, Languages.SHELL), editor("Python", pythonSample, Languages.PYTHON),
        editor("Kotlin", kotlinSample, "kotlin"), editor("Terraform (HCL)", hclSample, Languages.HCL))
    exitProcess(0)
}
