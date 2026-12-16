package lh.app.session

import lh.app.ui.Themes
import lh.app.ui.indexAt
import lh.app.ui.onClick
import lh.model.SessionState
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.CubicCurve2D
import java.awt.geom.Path2D
import java.awt.geom.Point2D
import java.awt.geom.RoundRectangle2D
import javax.swing.JPanel

/** One state of the graph; [missing] marks a jump target that is not defined. */
data class GraphNode(val name: String, val steps: Int, val missing: Boolean = false, val terminal: Boolean = false)

/** A transition from [from] to [to]; [label] says what triggers it (a branch condition, "no match", "timeout", "then", "goto"). */
data class GraphEdge(val from: String, val to: String, val label: String)

data class StateGraphModel(val nodes: List<GraphNode>, val edges: List<GraphEdge>, val start: String?) {
    companion object {
        /** States become nodes, every `goto`, branch case, `otherwise` and `onTimeout` an edge. A state that falls off its end terminates the session. */
        fun build(states: List<SessionState>, start: String?): StateGraphModel {
            val names = states.map { it.name }
            val edges = LinkedHashSet<GraphEdge>()
            fun add(from: String, to: String?, label: String) { if (!to.isNullOrBlank() && !to.contains("\${")) edges += GraphEdge(from, to, label) }
            for (st in states) for (s in st.steps) {
                when (s.op.lowercase()) {
                    "goto" -> add(st.name, s.goto, "goto")
                    "branch" -> { s.cases.forEach { c -> add(st.name, c.goto, c.`when`?.takeIf { it.isNotBlank() } ?: "else") }; add(st.name, s.otherwise, "otherwise") }
                    else -> { add(st.name, s.goto, s.name?.let { "then ($it)" } ?: "then"); add(st.name, s.otherwise, "no match"); add(st.name, s.onTimeout, "timeout") }
                }
            }
            val missing = edges.map { it.to }.filter { it !in names }.distinct()
            val out = edges.groupBy { it.from }
            val nodes = states.map { GraphNode(it.name, it.steps.size, terminal = out[it.name].isNullOrEmpty()) } + missing.map { GraphNode(it, 0, missing = true, terminal = true) }
            return StateGraphModel(nodes, edges.toList(), (start ?: names.firstOrNull()))
        }
    }

    /** Layer (column) of every node: the shortest distance from the start; nodes the start cannot reach go to a last column. */
    fun layers(): Map<String, Int> {
        val depth = LinkedHashMap<String, Int>()
        val queue = ArrayDeque<String>()
        start?.takeIf { s -> nodes.any { it.name == s } }?.let { depth[it] = 0; queue += it }
        while (queue.isNotEmpty()) { val n = queue.removeFirst(); edges.filter { it.from == n }.forEach { e -> if (e.to !in depth) { depth[e.to] = depth.getValue(n) + 1; queue += e.to } } }
        val unreachable = nodes.filter { it.name !in depth }
        if (unreachable.isNotEmpty()) { val last = (depth.values.maxOrNull() ?: -1) + 1; unreachable.forEach { depth[it.name] = last } }
        return depth
    }
}

/** Positions of the nodes (top-left corner) on an unscaled canvas. */
class GraphLayout(val model: StateGraphModel, val pos: Map<String, Point2D.Double>, val nodeW: Double, val nodeH: Double, val width: Double, val height: Double) {
    fun rect(name: String): RoundRectangle2D.Double? = pos[name]?.let { RoundRectangle2D.Double(it.x, it.y, nodeW, nodeH, 14.0, 14.0) }
    fun nodeAt(x: Double, y: Double): String? = model.nodes.firstOrNull { rect(it.name)?.contains(x, y) == true }?.name

    companion object {
        const val MARGIN = 30.0
        const val LEFT = 60.0
        fun of(model: StateGraphModel, nodeW: Double = 150.0, nodeH: Double = 46.0, gapX: Double = 150.0, gapY: Double = 34.0): GraphLayout {
            val layers = model.layers()
            val columns = model.nodes.groupBy { layers.getValue(it.name) }.toSortedMap()
            val tallest = columns.values.maxOfOrNull { it.size } ?: 1
            val colHeight = tallest * nodeH + (tallest - 1) * gapY
            val pos = LinkedHashMap<String, Point2D.Double>()
            for ((col, ns) in columns) {
                val h = ns.size * nodeH + (ns.size - 1) * gapY
                ns.forEachIndexed { i, n -> pos[n.name] = Point2D.Double(LEFT + col * (nodeW + gapX), MARGIN + 18 + (colHeight - h) / 2 + i * (nodeH + gapY)) }
            }
            val cols = (columns.keys.maxOrNull() ?: 0) + 1
            return GraphLayout(model, pos, nodeW, nodeH, LEFT + MARGIN + cols * nodeW + (cols - 1) * gapX, MARGIN * 2 + 36 + colHeight)
        }
    }
}

/**
 * Read-only state graph of a session, drawn with plain Java2D: states as rounded boxes, transitions as arrows labelled with
 * what triggers them. During a run the current state is highlighted and visited states are tinted. Clicking a state calls [onSelect].
 */
class StateGraphPanel : JPanel() {
    private var layout: GraphLayout = GraphLayout.of(StateGraphModel(emptyList(), emptyList(), null))
    var current: String? = null; private set
    var visited: Set<String> = emptySet(); private set
    var selected: String? = null
    var onSelect: (String) -> Unit = {}

    init {
        name = "session-graph"
        onClick(target = { e -> layout.nodeAt(e.x.toDouble(), e.y.toDouble())?.takeIf { n -> layout.model.nodes.none { it.name == n && it.missing } } }) { _, _, n ->
            selected = n as String; repaint(); onSelect(n)
        }
    }

    val graph: StateGraphModel get() = layout.model
    fun layoutOf(): GraphLayout = layout

    fun setStates(states: List<SessionState>, start: String?) {
        val next = StateGraphModel.build(states, start)
        if (next != layout.model) { layout = GraphLayout.of(next); preferredSize = Dimension(layout.width.toInt(), layout.height.toInt()); revalidate() }
        repaint()
    }

    fun setRun(current: String?, visited: Set<String>) { if (current != this.current || visited != this.visited) { this.current = current; this.visited = visited; repaint() } }

    override fun getPreferredSize(): Dimension = if (isPreferredSizeSet) super.getPreferredSize() else Dimension(layout.width.toInt(), layout.height.toInt())

    override fun paintComponent(g0: Graphics) {
        super.paintComponent(g0)
        val g = g0.create() as Graphics2D
        try { paintGraph(g) } finally { g.dispose() }
    }

    private fun dark(): Boolean = background.let { (it.red + it.green + it.blue) / 3 < 110 }

    private fun paintGraph(g: Graphics2D) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        val dark = dark()
        val ink = if (dark) Color(0xd0d7de) else Color(0x24292f)
        val muted = if (dark) Color(0x8b949e) else Color(0x57606a)
        val edgeColor = if (dark) Color(0x8b949e) else Color(0x6e7781)
        val m = layout.model
        if (m.nodes.isEmpty()) { g.color = muted; g.drawString("No states yet. Add a state in the Designer tab.", 24, 36); return }
        val base = g.font
        val small = base.deriveFont(Font.PLAIN, base.size2D - 1.5f)

        // start marker
        m.start?.let { s -> layout.rect(s)?.let { r ->
            g.color = edgeColor; g.stroke = BasicStroke(1.6f)
            g.drawLine((r.x - 26).toInt(), (r.y + r.height / 2).toInt(), r.x.toInt(), (r.y + r.height / 2).toInt())
            arrow(g, Point2D.Double(r.x - 6, r.y + r.height / 2), 0.0)
            g.font = small; g.drawString("start", (r.x - 34).toInt(), (r.y + r.height / 2 - 6).toInt())
        } }

        // edges first, then nodes on top
        val groups = m.edges.groupBy { it.from to it.to }
        for ((key, es) in groups) {
            val (from, to) = key
            val a = layout.rect(from) ?: continue; val b = layout.rect(to) ?: continue
            val backward = (layout.pos[to]?.x ?: 0.0) <= (layout.pos[from]?.x ?: 0.0)
            val label = es.joinToString(" | ") { it.label }.let { if (it.length > 34) it.take(33) + "…" else it }
            g.stroke = BasicStroke(1.4f)
            g.color = if (current == from && current != null && visited.contains(to)) Color(0xbf8700) else edgeColor
            val curve: CubicCurve2D.Double
            val mid: Point2D.Double
            val end: Point2D.Double; val angle: Double
            if (from == to) {
                val x = a.x + a.width * 0.35; val y = a.y
                curve = CubicCurve2D.Double(x, y, x - 26, y - 38, x + a.width * 0.3 + 26, y - 38, x + a.width * 0.3, y)
                mid = Point2D.Double(a.x + a.width * 0.5, y - 29); end = Point2D.Double(curve.x2, curve.y2); angle = Math.PI / 2 + 0.3
            } else if (!backward) {
                val sx = a.x + a.width; val sy = a.y + a.height / 2; val ex = b.x; val ey = b.y + b.height / 2
                val dx = maxOf(30.0, (ex - sx) / 2)
                curve = CubicCurve2D.Double(sx, sy, sx + dx, sy, ex - dx, ey, ex, ey)
                mid = Point2D.Double((sx + ex) / 2, (sy + ey) / 2 - 7); end = Point2D.Double(ex, ey); angle = 0.0
            } else {
                // back edge: leave from the bottom, arc below both boxes and come in at the bottom of the target
                val sx = a.x + a.width * 0.5; val sy = a.y + a.height; val ex = b.x + b.width * 0.5; val ey = b.y + b.height
                val drop = 34 + 8.0 * (groups.keys.indexOf(key) % 3)
                curve = CubicCurve2D.Double(sx, sy, sx, sy + drop + 24, ex, ey + drop + 24, ex, ey)
                mid = Point2D.Double((sx + ex) / 2, maxOf(sy, ey) + drop + 15); end = Point2D.Double(ex, ey); angle = -Math.PI / 2
            }
            g.draw(curve); arrow(g, end, angle)
            g.font = small; g.color = muted
            val w = g.fontMetrics.stringWidth(label)
            g.drawString(label, (mid.x - w / 2).toInt(), mid.y.toInt())
        }

        for (n in m.nodes) {
            val r = layout.rect(n.name) ?: continue
            val isCurrent = n.name == current; val wasVisited = n.name in visited
            g.color = when {
                n.missing -> if (dark) Color(0x5c1e1e) else Color(0xffebe9)
                isCurrent -> Color(0xffd33d)
                wasVisited -> if (dark) Color(0x1f4d2e) else Color(0xdafbe1)
                else -> if (dark) Color(0x21262d) else Color(0xf6f8fa)
            }
            g.fill(r)
            g.color = when { n.missing -> Color(0xcf222e); isCurrent -> Color(0x9a6700); n.name == selected -> Color(0x0969da); wasVisited -> Color(0x1a7f37); else -> edgeColor }
            g.stroke = BasicStroke(if (isCurrent || n.name == selected) 2.6f else 1.4f)
            g.draw(r)
            if (n.terminal && !n.missing) { g.stroke = BasicStroke(1f); g.draw(RoundRectangle2D.Double(r.x + 3, r.y + 3, r.width - 6, r.height - 6, 10.0, 10.0)) }
            g.color = if (isCurrent) Color(0x24292f) else ink
            g.font = base.deriveFont(Font.BOLD)
            val title = n.name.let { if (g.fontMetrics.stringWidth(it) > r.width - 14) it.take(18) + "…" else it }
            g.drawString(title, (r.x + (r.width - g.fontMetrics.stringWidth(title)) / 2).toInt(), (r.y + 20).toInt())
            g.font = small; g.color = if (isCurrent) Color(0x3d2f00) else muted
            val sub = if (n.missing) "not defined" else "${n.steps} step${if (n.steps == 1) "" else "s"}${if (n.terminal) ", ends" else ""}"
            g.drawString(sub, (r.x + (r.width - g.fontMetrics.stringWidth(sub)) / 2).toInt(), (r.y + 36).toInt())
        }
    }

    private fun arrow(g: Graphics2D, tip: Point2D.Double, angle: Double) {
        val p = Path2D.Double()
        p.moveTo(tip.x, tip.y)
        p.lineTo(tip.x - 9 * Math.cos(angle - 0.4), tip.y - 9 * Math.sin(angle - 0.4))
        p.lineTo(tip.x - 9 * Math.cos(angle + 0.4), tip.y - 9 * Math.sin(angle + 0.4))
        p.closePath()
        g.fill(p)
    }
}
