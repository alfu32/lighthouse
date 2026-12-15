package lh.editor

import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.event.InputEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.awt.event.MouseWheelEvent
import javax.swing.JPanel
import javax.swing.SwingUtilities
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import javax.swing.Timer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class CodeEditor : JPanel(), CodeEditorAdapter {
    private data class BufferPosition(val line: Int, val column: Int) : Comparable<BufferPosition> {
        override fun compareTo(other: BufferPosition): Int =
            compareValuesBy(this, other, BufferPosition::line, BufferPosition::column)
    }

    private data class FoldedSummary(
        val prefix: String,
        val suffix: String,
    )

    private data class CaretState(
        var caret: BufferPosition,
        var anchor: BufferPosition? = null,
    )

    private data class TextEdit(
        val stateIndex: Int,
        val startOffset: Int,
        val endOffset: Int,
        val replacement: String,
    )

    private data class EditPlan(
        val stateIndex: Int,
        val startOffset: Int,
        val endOffset: Int,
        val replacement: String,
        val resultingCaretOffset: Int,
    )

    private var editorFont = EditorFonts.code(14f)
    private var palette = EditorPalette.dark()
    private val buffer = TextBuffer()
    private val lines: TextBuffer get() = buffer
    private val collapsedFoldStarts = mutableSetOf<Int>()
    private var foldRangesCache: List<FoldRange>? = null
    private var foldStartMap: Map<Int, FoldRange> = emptyMap()
    private var foldGeneration = 0L
    private val foldRecomputeTimer = Timer(300) { scheduleAsyncFolds() }.apply { isRepeats = false }
    private var rowIndexCache: RowIndex? = null
    private val cursors = mutableListOf(CaretState(BufferPosition(0, 0)))
    private val undoLog = UndoLog()
    private var largeTextMode = false

    /** Thresholds for very large documents; see [EditorLimits]. */
    var limits: EditorLimits = EditorLimits()
        set(value) {
            field = value
            tokenCache.clear()
            invalidateFoldsFull()
            repaint()
        }
    private val tokenCache = object : LinkedHashMap<String, List<SyntaxToken>>(1024, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<SyntaxToken>>?): Boolean =
            size > limits.tokenCacheEntries
    }
    private val changeTimer = Timer(150) { fireTextChanged() }.apply { isRepeats = false }
    private var findQuery: FindQuery? = null
    private var findCompiled: CompiledQuery? = null
    private var currentMatch: FindMatch? = null
    private var bracketPair: BracketPair? = null
    private val scrollbarWidth = 10
    private var scrollbarDragOffset = -1
    private var scrollVisualRow = 0
    private var readOnly = false
    private var languageId = ""
    private var context = EditorContext()
    private var variableHook: VariableHook? = VariableHook.Default
    private var diagnostics: List<Diagnostic> = emptyList()
    private var declarationSymbols: List<DeclarationSymbol> = emptyList()
    private val declarationSymbolsTimer = Timer(320) { refreshDeclarationSymbolsNow() }.apply {
        isRepeats = false
    }
    private var semanticIdentifierColors: Map<String, Color> = emptyMap()
    private var pinnedHeader: String = ""
    private var completionItems: List<Completion> = emptyList()
    private var completionIndex = 0
    private var completionScrollOffset = 0
    private var hoverPoint: Point? = null
    private var hoverPosition: BufferPosition? = null
    private var hoverInfo: HoverInfo? = null
    private val typeHoverTimer = Timer(800) { resolveHoverInfo() }.apply { isRepeats = false }
    private var cursorVisible = true
    private val menuMask = runCatching { Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx }
        .getOrDefault(InputEvent.CTRL_DOWN_MASK)

    private var caret: BufferPosition
        get() = primaryCursor().caret
        set(value) {
            primaryCursor().caret = value
        }

    private var selectionAnchor: BufferPosition?
        get() = primaryCursor().anchor
        set(value) {
            primaryCursor().anchor = value
        }

    override var onTextChanged: ((String) -> Unit)? = null
    override var onCursorChanged: ((EditorCursor) -> Unit)? = null
    override var onCompletionRequested: ((CompletionRequest) -> List<Completion>)? = null
    override var onDeclarationSymbolsRequested: ((CompletionRequest) -> List<DeclarationSymbol>)? = null
        set(value) {
            field = value
            refreshDeclarationSymbols()
        }
    override var onHoverInfoRequested: ((HoverRequest) -> HoverInfo?)? = null
    /**
     * Value reader/editor hook for `{{variable}}` references: called when the pointer rests on one, on Ctrl/Cmd+click, and on the
     * keyboard shortcut (Ctrl+Shift+Space or Alt+Enter with the caret inside it). When set, the painted hover text is not used
     * for variables.
     */
    var onVariableActivated: ((VariableActivation) -> Unit)? = null
    /** The pointer left the `{{variable}}` it was resting on. */
    var onVariableHoverEnded: (() -> Unit)? = null
    /** Completion of variable names while typing inside `{{` (also offered on Ctrl+Space there). */
    var onVariableCompletion: ((VariableCompletionRequest) -> List<Completion>)? = null
    private var variableHoverKey: Triple<Int, Int, Int>? = null
    private var mouseDown = false
    private val variableHoverTimer = Timer(350) { fireVariableHover() }.apply { isRepeats = false }
    var onUndoRequested: (() -> Unit)? = null
    var onRedoRequested: (() -> Unit)? = null

    init {
        buffer.listener = { splice -> onBufferSplice(splice) }
        isFocusable = true
        focusTraversalKeysEnabled = false
        background = palette.background
        foreground = palette.defaultText
        preferredSize = Dimension(900, 520)
        toolTipText = null

        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) = handleKeyPressed(e)
            override fun keyTyped(e: KeyEvent) = handleKeyTyped(e)
        })
        addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                requestFocusInWindow()
                clearHover()
                mouseDown = true
                if (onVariableActivated != null && (e.modifiersEx and menuMask) != 0 && e.button == MouseEvent.BUTTON1 && activateVariableAt(e.point, VariableTrigger.Click)) {
                    e.consume()
                    return
                }
                if (handleScrollbarPress(e)) {
                    e.consume()
                    return
                }
                if (toggleFoldAt(e.point)) {
                    e.consume()
                    return
                }
                completionIndexAt(e.point)?.let { index ->
                    completionIndex = index
                    applyCompletion(completionItems[index])
                    e.consume()
                    return
                }
                val pos = positionAt(e.point)
                if (e.isAltDown) {
                    toggleCursor(pos)
                } else if (e.clickCount >= 2) {
                    selectWordAt(pos)
                } else if (e.isShiftDown) {
                    cursorStates().forEach { state ->
                        if (state.anchor == null) state.anchor = state.caret
                        state.caret = pos
                    }
                } else {
                    cursors.clear()
                    cursors += CaretState(pos)
                }
                hideCompletions()
                notifyCursor()
                repaint()
            }

            override fun mouseReleased(e: MouseEvent) {
                mouseDown = false
                scrollbarDragOffset = -1
                notifyCursor()
            }
        })
        addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseDragged(e: MouseEvent) {
                variableHoverTimer.stop()
                if (scrollbarDragOffset >= 0) {
                    dragScrollbar(e.y)
                    return
                }
                val pos = positionAt(e.point)
                cursorStates().forEach { state ->
                    if (state.anchor == null) state.anchor = state.caret
                    state.caret = pos
                }
                ensureCaretVisible()
                notifyCursor()
                repaint()
            }

            override fun mouseMoved(e: MouseEvent) {
                if (completionItems.isNotEmpty()) return
                if (onVariableActivated != null) trackVariableHover(e.point)
                updateDiagnosticTooltip(e.point)
                val position = positionAt(e.point)
                if (position == hoverPosition && hoverPoint == e.point) return
                hoverPosition = position
                hoverPoint = e.point
                hoverInfo = null
                typeHoverTimer.restart()
                repaint()
            }
        })
        addMouseListener(object : MouseAdapter() {
            override fun mouseExited(e: MouseEvent) {
                clearHover()
                if (variableHoverKey != null) { variableHoverKey = null; variableHoverTimer.stop(); onVariableHoverEnded?.invoke() }
                updateToolTip()
            }
        })
        addMouseWheelListener { e: MouseWheelEvent ->
            if (completionItems.isNotEmpty()) {
                scrollCompletions((e.preciseWheelRotation * 3).toInt())
                e.consume()
                return@addMouseWheelListener
            }
            scrollVisualRow = (scrollVisualRow + (e.preciseWheelRotation * 3).toInt())
                .coerceIn(0, maxScrollVisualRow())
            repaint()
        }
        Timer(530) {
            cursorVisible = !cursorVisible
            if (hasFocus()) repaint()
        }.start()
    }

    override fun setText(text: String) {
        if (buffer.contentEquals(text)) return
        resetDocument(TextBuffer.splitLines(text))
    }

    private fun resetDocument(newLines: List<String>) {
        changeTimer.stop()
        buffer.setAll(newLines)
        cursors.clear()
        cursors += CaretState(BufferPosition(0, 0))
        collapsedFoldStarts.clear()
        invalidateFoldsFull()
        tokenCache.clear()
        scrollVisualRow = 0
        undoLog.clear()
        currentMatch = null
        hideCompletions()
        clearHover()
        refreshDeclarationSymbols()
        notifyCursor()
        repaint()
    }

    /** Full text (`\n` separators). Cached until the next change, so repeated calls are free. */
    override fun getText(): String = buffer.text()

    override fun setLanguage(languageId: String) {
        this.languageId = RegexSyntaxHighlighter.normalizeLanguage(languageId)
        tokenCache.clear()
        invalidateFoldsFull()
        refreshDeclarationSymbols()
        updateToolTip()
        clearHover()
        repaint()
    }

    override fun setVariableHook(hook: VariableHook?) {
        variableHook = hook
        tokenCache.clear()
        repaint()
    }

    override fun setReadOnly(readOnly: Boolean) {
        this.readOnly = readOnly
        repaint()
    }

    override fun setDiagnostics(diagnostics: List<Diagnostic>) {
        this.diagnostics = diagnostics
        updateToolTip()
        repaint()
    }

    override fun setContext(context: EditorContext) {
        this.context = context
        refreshDeclarationSymbols()
        clearHover()
    }

    override fun setSemanticIdentifierColors(colors: Map<String, Color>) {
        semanticIdentifierColors = colors.filterKeys(String::isNotBlank)
        tokenCache.clear()
        repaint()
    }

    fun setEditorPalette(next: EditorPalette) {
        palette = next
        tokenCache.clear()
        background = next.background
        foreground = next.defaultText
        repaint()
    }

    override fun setPinnedHeader(text: String?) {
        val next = text.orEmpty().lineSequence().joinToString(" ") { it.trim() }.trim()
        if (pinnedHeader == next) return
        pinnedHeader = next
        revalidate()
        repaint()
    }

    override fun focus() {
        requestFocusInWindow()
    }

    /** Bring a diagnostic line into view without changing the caret or selection. */
    fun revealDiagnostic(line: Int?) {
        val targetLine = line?.minus(1) ?: return
        if (targetLine !in 0 until lines.size) return
        revealLine(targetLine)
        val rows = visualRowsForCurrentViewport()
        if (!rows.isLineVisible(targetLine)) return
        scrollVisualRow = rows.firstRowOfLine(targetLine).coerceIn(0, maxScrollVisualRow(rows))
        repaint()
    }

    fun commandUndo() = undo()

    fun commandRedo() = redo()

    fun commandCopy(): Boolean = copySelection()

    fun commandCut(): Boolean = cutSelection()

    fun commandPaste() = pasteClipboard()

    fun setEditorFont(font: Font) {
        editorFont = font
        revalidate()
        repaint()
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g2.font = editorFont
        val metrics = g2.fontMetrics
        val lineHeight = metrics.height
        val charWidth = max(1, metrics.charWidth('M'))
        val gutterWidth = gutterWidth(metrics, charWidth)
        val bodyTop = pinnedHeaderHeight(metrics)
        val visibleRows = max(1, (height - bodyTop) / lineHeight)
        val visualRows = visualRows(metrics, charWidth, gutterWidth)
        scrollVisualRow = scrollVisualRow.coerceIn(0, maxScrollVisualRow(visualRows))

        g2.color = palette.background
        g2.fillRect(0, 0, width, height)
        if (pinnedHeader.isNotBlank()) {
            drawPinnedHeader(g2, metrics, lineHeight, charWidth, gutterWidth)
        }
        val bodyGraphics = g2.create(0, bodyTop, width, (height - bodyTop).coerceAtLeast(1)) as Graphics2D
        drawGutter(bodyGraphics, metrics, lineHeight, charWidth, gutterWidth, visibleRows, visualRows)
        for (row in 0 until visibleRows) {
            val visualRow = visualRows.getOrNull(scrollVisualRow + row) ?: break
            val baseline = row * lineHeight + metrics.ascent
            drawLineBackground(bodyGraphics, visualRow, row, lineHeight, charWidth, gutterWidth, visualRows)
            drawSelection(bodyGraphics, visualRow, row, lineHeight, charWidth, gutterWidth)
            drawFindMatches(bodyGraphics, visualRow, row, lineHeight, charWidth, gutterWidth)
            drawHighlightedLine(bodyGraphics, lines[visualRow.lineIndex], visualRow, gutterWidth, baseline, charWidth)
            drawBrackets(bodyGraphics, visualRow, row, lineHeight, charWidth, gutterWidth)
            drawDiagnostics(bodyGraphics, visualRow, row, lineHeight, gutterWidth, charWidth)
        }
        drawScrollbar(bodyGraphics, visualRows)
        drawCaret(bodyGraphics, metrics, lineHeight, charWidth, gutterWidth, visibleRows, visualRows)
        drawCompletionPopup(bodyGraphics, metrics, lineHeight, charWidth, gutterWidth, visibleRows, visualRows)
        drawHoverPopup(bodyGraphics, metrics, lineHeight)
        bodyGraphics.dispose()
        drawEditorStatus(g2, metrics)
    }

    private fun drawPinnedHeader(
        g2: Graphics2D,
        metrics: FontMetrics,
        lineHeight: Int,
        charWidth: Int,
        gutterWidth: Int,
    ) {
        g2.color = palette.gutterBackground
        g2.fillRect(0, 0, gutterWidth, lineHeight)
        g2.color = palette.separator
        g2.drawLine(gutterWidth - 1, 0, gutterWidth - 1, lineHeight)
        drawHighlightedText(g2, pinnedHeader, gutterWidth, metrics.ascent)
        if (scrollVisualRow > 0) {
            g2.color = palette.border
            g2.drawLine(0, lineHeight - 1, width, lineHeight - 1)
        }
    }

    private fun drawHighlightedText(g2: Graphics2D, text: String, x: Int, baseline: Int) {
        val tokens = RegexSyntaxHighlighter.highlightLine(
            languageId,
            text,
            declarationSymbols,
            semanticIdentifierColors,
            palette.syntax,
            variableHook,
        )
        var cursor = 0
        var drawX = x
        fun draw(segment: String, color: Color) {
            if (segment.isEmpty()) return
            g2.color = color
            g2.drawString(segment, drawX, baseline)
            drawX += g2.fontMetrics.stringWidth(segment)
        }
        tokens.forEach { token ->
            if (cursor < token.start) draw(text.substring(cursor, token.start), palette.defaultText)
            draw(text.substring(token.start, token.endExclusive), token.color)
            cursor = token.endExclusive
        }
        if (cursor < text.length) draw(text.substring(cursor), palette.defaultText)
    }

    private fun handleKeyPressed(e: KeyEvent) {
        cursorVisible = true
        clearHover()
        if (completionItems.isNotEmpty() && handleCompletionKey(e)) return
        val menu = (e.modifiersEx and menuMask) != 0
        val shift = e.isShiftDown
        if (onVariableActivated != null &&
            ((e.keyCode == KeyEvent.VK_SPACE && shift && (menu || e.isControlDown)) || (e.keyCode == KeyEvent.VK_ENTER && e.isAltDown && !shift)) &&
            activateVariableAtCaret()
        ) {
            e.consume()
            return
        }

        if (menu) {
            when (e.keyCode) {
                KeyEvent.VK_A -> {
                    selectAll()
                    e.consume()
                    return
                }
                KeyEvent.VK_C -> {
                    copySelection()
                    e.consume()
                    return
                }
                KeyEvent.VK_X -> {
                    cutSelection()
                    e.consume()
                    return
                }
                KeyEvent.VK_V -> {
                    pasteClipboard()
                    e.consume()
                    return
                }
                KeyEvent.VK_Z -> {
                    if (e.isShiftDown) {
                        onRedoRequested?.invoke() ?: redo()
                    } else {
                        onUndoRequested?.invoke() ?: undo()
                    }
                    e.consume()
                    return
                }
                KeyEvent.VK_Y -> {
                    onRedoRequested?.invoke() ?: redo()
                    e.consume()
                    return
                }
                KeyEvent.VK_F, KeyEvent.VK_H -> {
                    if (onFindRequested != null) {
                        onFindRequested?.invoke()
                        e.consume()
                        return
                    }
                }
                KeyEvent.VK_SPACE -> {
                    requestCompletions()
                    e.consume()
                    return
                }
            }
        }

        if (e.isAltDown && e.keyCode == KeyEvent.VK_UP) {
            addAdjacentCursors(-1)
            e.consume()
            return
        }
        if (e.isAltDown && e.keyCode == KeyEvent.VK_DOWN) {
            addAdjacentCursors(1)
            e.consume()
            return
        }

        when (e.keyCode) {
            KeyEvent.VK_LEFT -> moveHorizontal(-1, shift, e.isControlDown)
            KeyEvent.VK_RIGHT -> moveHorizontal(1, shift, e.isControlDown)
            KeyEvent.VK_UP -> moveVertical(-1, shift)
            KeyEvent.VK_DOWN -> moveVertical(1, shift)
            KeyEvent.VK_HOME -> moveToLineBoundary(start = true, expand = shift)
            KeyEvent.VK_END -> moveToLineBoundary(start = false, expand = shift)
            KeyEvent.VK_PAGE_UP -> moveVertical(-visibleRowCount(), shift)
            KeyEvent.VK_PAGE_DOWN -> moveVertical(visibleRowCount(), shift)
            KeyEvent.VK_TAB -> {
                if (selectionRanges().isNotEmpty()) {
                    edit {
                        if (shift) dedentSelectedLines() else indentSelectedLines()
                    }
                } else if (shift) {
                    edit { dedentCurrentLine() }
                } else {
                    edit { insertTextAtCursors(" ".repeat(EditorSettings.indentSpaces)) }
                }
            }
            KeyEvent.VK_BACK_SPACE -> {
                if (e.isControlDown) edit { deleteWordBackward() } else edit(EditKind.DELETING) { deleteBackward() }
            }
            KeyEvent.VK_DELETE -> {
                if (e.isControlDown) edit { deleteWordForward() } else edit(EditKind.DELETING) { deleteForward() }
            }
            KeyEvent.VK_F3 -> if (shift) findPrevious() else findNext()
            KeyEvent.VK_ENTER -> edit { insertTextAtCursors("\n") }
            KeyEvent.VK_ESCAPE -> hideCompletions()
            else -> return
        }
        e.consume()
    }

    private fun handleKeyTyped(e: KeyEvent) {
        if (readOnly || e.isControlDown || e.isMetaDown || e.isAltDown) return
        val char = e.keyChar
        if (char == KeyEvent.CHAR_UNDEFINED || char < ' ' || char == '\u007f') return
        cursorVisible = true
        clearHover()
        edit(EditKind.TYPING) { insertTextAtCursors(char.toString()) }
        if (onVariableCompletion != null && variableCompletionContext() != null) requestCompletions()
        e.consume()
    }

    private fun handleCompletionKey(e: KeyEvent): Boolean {
        when (e.keyCode) {
            KeyEvent.VK_ESCAPE -> hideCompletions()
            KeyEvent.VK_UP -> {
                completionIndex = (completionIndex - 1).coerceAtLeast(0)
                ensureCompletionVisible()
            }
            KeyEvent.VK_DOWN -> {
                completionIndex = (completionIndex + 1).coerceAtMost(completionItems.lastIndex)
                ensureCompletionVisible()
            }
            KeyEvent.VK_PAGE_UP -> {
                completionIndex = (completionIndex - visibleCompletionRows()).coerceAtLeast(0)
                ensureCompletionVisible()
            }
            KeyEvent.VK_PAGE_DOWN -> {
                completionIndex = (completionIndex + visibleCompletionRows()).coerceAtMost(completionItems.lastIndex)
                ensureCompletionVisible()
            }
            KeyEvent.VK_ENTER, KeyEvent.VK_TAB -> applyCompletion(completionItems[completionIndex])
            else -> return false
        }
        repaint()
        e.consume()
        return true
    }

    private fun requestCompletions() {
        variableCompletionContext()?.let { ctx ->
            val handler = onVariableCompletion
            if (handler != null) {
                val line = caret.line
                val start = offsetFor(BufferPosition(line, ctx.nameStart))
                val end = offsetFor(caret)
                completionItems = handler(VariableCompletionRequest(ctx.prefix)).map {
                    it.copy(replacementRange = CodeRange(start, end), insertText = if (ctx.closed) it.insertText else it.insertText + "}}")
                }
                completionIndex = 0
                completionScrollOffset = 0
                repaint()
                return
            }
        }
        val request = currentCompletionRequest() ?: return
        completionItems = onCompletionRequested?.invoke(request).orEmpty()
        completionIndex = 0
        completionScrollOffset = 0
        repaint()
    }

    private fun refreshDeclarationSymbols() {
        declarationSymbolsTimer.stop()
        refreshDeclarationSymbolsNow()
    }

    private fun scheduleDeclarationSymbolsRefresh() {
        if (onDeclarationSymbolsRequested != null && !largeTextMode) declarationSymbolsTimer.restart()
    }

    private fun refreshDeclarationSymbolsNow() {
        val callback = onDeclarationSymbolsRequested
        val next = if (callback == null || largeTextMode) emptyList() else currentCompletionRequest()?.let(callback).orEmpty()
        if (next != declarationSymbols) {
            declarationSymbols = next
            tokenCache.clear()
        }
        repaint()
    }

    private fun currentCompletionRequest(): CompletionRequest? {
        val currentCaret = caret
        val line = lines.getOrElse(currentCaret.line) { "" }
        return CompletionRequest(
            context = context,
            languageId = languageId,
            cursorOffset = offsetFor(currentCaret),
            fullText = buffer.text(),
            currentLine = line,
            prefix = currentPrefix(),
        )
    }

    private fun applyCompletion(suggestion: Completion) {
        val currentCaret = caret
        val prefix = currentPrefix()
        val range = suggestion.replacementRange
        val start = range?.let { positionFromOffset(it.start) }
            ?: BufferPosition(currentCaret.line, (currentCaret.column - prefix.length).coerceAtLeast(0))
        val end = range?.let { positionFromOffset(it.end) } ?: currentCaret
        cursors.clear()
        cursors += CaretState(caret = end, anchor = start)
        edit { insertTextAtCursors(suggestion.insertText) }
        hideCompletions()
    }

    private fun edit(kind: EditKind = EditKind.OTHER, operation: () -> Unit) {
        if (readOnly) return
        undoLog.begin(kind, caretSnaps(), System.currentTimeMillis())
        val versionBefore = buffer.version
        try {
            operation()
        } finally {
            undoLog.commit(caretSnaps(), System.currentTimeMillis())
        }
        hideCompletions()
        if (buffer.version == versionBefore) {
            repaint()
            return
        }
        scheduleDeclarationSymbolsRefresh()
        notifyTextChanged()
    }

    /** Apply a line splice to the buffer and record it in the current undo step. */
    private fun spliceRecorded(startLine: Int, removeCount: Int, newLines: List<String>) {
        undoLog.record(buffer.splice(startLine, removeCount, newLines))
    }

    private fun insertTextAtCursors(value: String) {
        applyMultiTextEdit(value) { state ->
            val range = selectionRange(state)
            if (range != null) {
                val start = offsetFor(range.first)
                val end = offsetFor(range.second)
                EditPlan(cursorIndex(state), start, end, value, start + value.length)
            } else {
                val offset = offsetFor(state.caret)
                EditPlan(cursorIndex(state), offset, offset, value, offset + value.length)
            }
        }
    }

    private fun deleteBackward() {
        applyDeletion { state ->
            val range = selectionRange(state)
            if (range != null) {
                EditPlan(cursorIndex(state), offsetFor(range.first), offsetFor(range.second), "", offsetFor(range.first))
            } else if (state.caret.column > 0) {
                val end = offsetFor(state.caret)
                EditPlan(cursorIndex(state), end - 1, end, "", end - 1)
            } else if (state.caret.line > 0) {
                val currentStart = lineStartOffset(state.caret.line)
                EditPlan(cursorIndex(state), currentStart - 1, currentStart, "", currentStart - 1)
            } else {
                null
            }
        }
    }

    private fun deleteForward() {
        applyDeletion { state ->
            val range = selectionRange(state)
            if (range != null) {
                EditPlan(cursorIndex(state), offsetFor(range.first), offsetFor(range.second), "", offsetFor(range.first))
            } else if (state.caret.column < lines[state.caret.line].length) {
                val start = offsetFor(state.caret)
                EditPlan(cursorIndex(state), start, start + 1, "", start)
            } else if (state.caret.line < lines.lastIndex) {
                val start = offsetFor(state.caret)
                EditPlan(cursorIndex(state), start, start + 1, "", start)
            } else {
                null
            }
        }
    }

    private fun deleteWordBackward() {
        applyDeletion { state ->
            val range = selectionRange(state)
            if (range != null) {
                EditPlan(cursorIndex(state), offsetFor(range.first), offsetFor(range.second), "", offsetFor(range.first))
            } else {
                val caretOffset = offsetFor(state.caret)
                val start = wordBoundaryLeft(state.caret)
                if (start == state.caret) null else EditPlan(cursorIndex(state), offsetFor(start), caretOffset, "", offsetFor(start))
            }
        }
    }

    private fun deleteWordForward() {
        applyDeletion { state ->
            val range = selectionRange(state)
            if (range != null) {
                EditPlan(cursorIndex(state), offsetFor(range.first), offsetFor(range.second), "", offsetFor(range.first))
            } else {
                val caretOffset = offsetFor(state.caret)
                val end = wordBoundaryRight(state.caret)
                if (end == state.caret) null else EditPlan(cursorIndex(state), caretOffset, offsetFor(end), "", caretOffset)
            }
        }
    }

    private fun undo() {
        val group = undoLog.popUndo() ?: return
        for (s in group.splices.asReversed()) buffer.splice(s.startLine, s.newLines.size, s.oldLines)
        undoLog.pushRedo(group)
        restoreCarets(group.before)
        afterHistoryChange()
    }

    private fun redo() {
        val group = undoLog.popRedo() ?: return
        for (s in group.splices) buffer.splice(s.startLine, s.oldLines.size, s.newLines)
        undoLog.pushUndo(group)
        restoreCarets(group.after)
        afterHistoryChange()
    }

    private fun afterHistoryChange() {
        hideCompletions()
        scheduleDeclarationSymbolsRefresh()
        notifyTextChanged()
    }

    private fun caretSnaps(): List<CaretSnap> = cursors.map {
        CaretSnap(it.caret.line, it.caret.column, it.anchor?.line ?: -1, it.anchor?.column ?: -1)
    }

    private fun restoreCarets(snaps: List<CaretSnap>) {
        cursors.clear()
        for (snap in snaps) {
            val caretPos = clamp(BufferPosition(snap.line, snap.column))
            val anchor = if (snap.hasAnchor) clamp(BufferPosition(snap.anchorLine, snap.anchorColumn)) else null
            cursors += CaretState(caretPos, anchor)
        }
        if (cursors.isEmpty()) cursors += CaretState(BufferPosition(0, 0))
    }

    private fun copySelection(): Boolean {
        val text = selectionText()
        if (text.isEmpty()) return false
        runCatching {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        }
        return true
    }

    private fun cutSelection(): Boolean {
        if (!copySelection()) return false
        edit { deleteSelections() }
        return true
    }

    private fun pasteClipboard() {
        val text = runCatching {
            Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as? String
        }.getOrNull() ?: return
        edit { insertTextAtCursors(text) }
    }

    private fun selectAll() {
        cursors.clear()
        cursors += CaretState(caret = BufferPosition(lines.lastIndex, lines.last().length), anchor = BufferPosition(0, 0))
        notifyCursor()
        repaint()
    }

    private fun moveHorizontal(delta: Int, expand: Boolean, word: Boolean) {
        cursorStates().forEach { state ->
            val target = if (word) nextWordPosition(state.caret, delta) else stepHorizontal(state.caret, delta)
            if (expand && state.anchor == null) state.anchor = state.caret
            if (!expand) state.anchor = null
            state.caret = skipCollapsedPosition(clamp(target), delta)
        }
        ensureCaretVisible()
        notifyCursor()
        repaint()
    }

    private fun moveVertical(delta: Int, expand: Boolean) {
        cursorStates().forEach { state ->
            val line = visibleVerticalTarget(state.caret.line, delta)
            val column = state.caret.column.coerceAtMost(lines[line].length)
            if (expand && state.anchor == null) state.anchor = state.caret
            if (!expand) state.anchor = null
            state.caret = BufferPosition(line, column)
        }
        ensureCaretVisible()
        notifyCursor()
        repaint()
    }

    private fun visibleVerticalTarget(currentLine: Int, delta: Int): Int {
        val target = (currentLine + delta).coerceIn(0, lines.lastIndex)
        val fold = collapsedFoldContaining(target) ?: return target
        return if (delta < 0) {
            fold.startLine
        } else {
            (fold.endLine + 1).coerceAtMost(lines.lastIndex)
        }
    }

    private fun skipCollapsedPosition(position: BufferPosition, delta: Int): BufferPosition {
        val fold = collapsedFoldContaining(position.line) ?: return position
        return if (delta < 0) {
            BufferPosition(fold.startLine, lines[fold.startLine].length)
        } else {
            BufferPosition((fold.endLine + 1).coerceAtMost(lines.lastIndex), 0)
        }
    }

    private fun moveToLineBoundary(start: Boolean, expand: Boolean) {
        cursorStates().forEach { state ->
            if (expand && state.anchor == null) state.anchor = state.caret
            if (!expand) state.anchor = null
            state.caret = clamp(BufferPosition(state.caret.line, if (start) 0 else lines[state.caret.line].length))
        }
        ensureCaretVisible()
        notifyCursor()
        repaint()
    }

    private fun stepHorizontal(position: BufferPosition, delta: Int): BufferPosition =
        if (delta < 0) {
            when {
                position.column > 0 -> BufferPosition(position.line, position.column - 1)
                position.line > 0 -> BufferPosition(position.line - 1, lines[position.line - 1].length)
                else -> position
            }
        } else {
            when {
                position.column < lines[position.line].length -> BufferPosition(position.line, position.column + 1)
                position.line < lines.lastIndex -> BufferPosition(position.line + 1, 0)
                else -> position
            }
        }

    private fun nextWordPosition(position: BufferPosition, delta: Int): BufferPosition =
        if (delta < 0) wordBoundaryLeft(position) else wordBoundaryRight(position)

    private fun wordBoundaryLeft(position: BufferPosition): BufferPosition {
        var current = position
        if (current.column == 0 && current.line == 0) return current
        if (current.column == 0) current = BufferPosition(current.line - 1, lines[current.line - 1].length)
        while (current.column > 0 && lines[current.line][current.column - 1].isWhitespace()) {
            current = BufferPosition(current.line, current.column - 1)
        }
        while (current.column > 0 && !lines[current.line][current.column - 1].isWhitespace()) {
            current = BufferPosition(current.line, current.column - 1)
        }
        return current
    }

    private fun wordBoundaryRight(position: BufferPosition): BufferPosition {
        var current = position
        if (current.column == lines[current.line].length && current.line == lines.lastIndex) return current
        while (current.column < lines[current.line].length && lines[current.line][current.column].isWhitespace()) {
            current = BufferPosition(current.line, current.column + 1)
        }
        while (current.column < lines[current.line].length && !lines[current.line][current.column].isWhitespace()) {
            current = BufferPosition(current.line, current.column + 1)
        }
        if (current.column == lines[current.line].length && current.line < lines.lastIndex) return BufferPosition(current.line + 1, 0)
        return current
    }

    private fun drawGutter(
        g2: Graphics2D,
        metrics: FontMetrics,
        lineHeight: Int,
        charWidth: Int,
        gutterWidth: Int,
        visibleRows: Int,
        visualRows: List<VisualRow>,
    ) {
        g2.color = palette.gutterBackground
        g2.fillRect(0, 0, gutterWidth, bodyHeight())
        g2.color = palette.mutedText
        for (row in 0 until visibleRows) {
            val visualRow = visualRows.getOrNull(scrollVisualRow + row) ?: break
            if (visualRow.startColumn != 0) continue
            val label = (visualRow.lineIndex + 1).toString().padStart((lines.size + 1).toString().length)
            val labelX = charWidth * 2
            val baseline = row * lineHeight + metrics.ascent
            g2.color = palette.mutedText
            g2.drawString(label, labelX, baseline)
            foldRangeStartingAt(visualRow.lineIndex)?.let { fold ->
                val collapsed = collapsedFoldStarts.contains(fold.startLine)
                val markerX = foldMarkerX(label, metrics, charWidth)
                g2.color = palette.foldMarker
                g2.drawString(
                    if (collapsed) "+" else "-",
                    markerX,
                    baseline,
                )
                if (collapsed) {
                    g2.drawLine(
                        labelX,
                        baseline + 2,
                        labelX + metrics.stringWidth(label),
                        baseline + 2,
                    )
                }
            }
            diagnostics.firstOrNull { it.line == visualRow.lineIndex + 1 }?.let { diagnostic ->
                g2.color = when (diagnostic.severity) {
                    DiagnosticSeverity.Error -> palette.diagnosticError
                    DiagnosticSeverity.Warning -> palette.diagnosticWarning
                    DiagnosticSeverity.Info -> palette.diagnosticInfo
                }
                val markerSize = (lineHeight / 2).coerceAtLeast(6)
                g2.fillOval(charWidth + 2, row * lineHeight + (lineHeight - markerSize) / 2, markerSize, markerSize)
                g2.color = palette.mutedText
            }
        }
        g2.color = palette.separator
        g2.drawLine(gutterWidth - 1, 0, gutterWidth - 1, bodyHeight())
    }

    private fun drawLineBackground(
        g2: Graphics2D,
        visualRow: VisualRow,
        row: Int,
        lineHeight: Int,
        charWidth: Int,
        gutterWidth: Int,
        visualRows: List<VisualRow>,
    ) {
        diagnostics.firstOrNull { it.line == visualRow.lineIndex + 1 }?.let { diagnostic ->
            val startX = if (diagnostic.column == null) {
                gutterWidth
            } else {
                val diagnosticColumn = (diagnostic.column ?: return@let).coerceAtLeast(1) - 1
                if (diagnosticColumn >= visualRow.endColumn) return@let
                val startColumn = max(diagnosticColumn, visualRow.startColumn)
                gutterWidth + (startColumn - visualRow.startColumn) * charWidth
            }
            if (startX < width) {
                g2.color = when (diagnostic.severity) {
                    DiagnosticSeverity.Error -> Color(palette.diagnosticError.red, palette.diagnosticError.green, palette.diagnosticError.blue, 0x24)
                    DiagnosticSeverity.Warning -> Color(palette.diagnosticWarning.red, palette.diagnosticWarning.green, palette.diagnosticWarning.blue, 0x24)
                    DiagnosticSeverity.Info -> Color(palette.diagnosticInfo.red, palette.diagnosticInfo.green, palette.diagnosticInfo.blue, 0x24)
                }
                g2.fillRect(startX, row * lineHeight, width - startX, lineHeight)
            }
        }
        if (visualRows.indexOfCaret(caret) == scrollVisualRow + row) {
            g2.color = Color(palette.caret.red, palette.caret.green, palette.caret.blue, 0x20)
            g2.fillRect(gutterWidth, row * lineHeight, width - gutterWidth, lineHeight)
        }
    }

    private fun drawHighlightedLine(
        g2: Graphics2D,
        line: String,
        visualRow: VisualRow,
        gutterWidth: Int,
        baseline: Int,
        charWidth: Int,
    ) {
        if (visualRow.foldedEndLine > visualRow.lineIndex) {
            drawFoldedLine(g2, visualRow, gutterWidth, baseline, charWidth)
            return
        }
        val start = visualRow.startColumn.coerceAtMost(line.length)
        val end = visualRow.endColumn.coerceAtMost(line.length)
        if (start >= end) return
        val tokens = tokensFor(line, start, end)
        var cursor = start

        fun drawSegment(segmentStart: Int, segmentEnd: Int, color: Color) {
            if (segmentEnd <= segmentStart) return
            g2.color = color
            val x = gutterWidth + (segmentStart - start) * charWidth
            g2.drawString(line.substring(segmentStart, segmentEnd), x, baseline)
        }

        tokens.forEach { token ->
            val tokenStart = token.start.coerceAtLeast(start)
            val tokenEnd = token.endExclusive.coerceAtMost(end)
            if (tokenEnd <= tokenStart) return@forEach
            if (cursor < tokenStart) drawSegment(cursor, tokenStart, palette.defaultText)
            drawSegment(tokenStart, tokenEnd, token.color)
            cursor = tokenEnd.coerceAtLeast(cursor)
        }
        if (cursor < end) drawSegment(cursor, end, palette.defaultText)
        if (diagnostics.any { it.line == visualRow.lineIndex + 1 }) {
            g2.color = palette.diagnosticError
            g2.fillRect(gutterWidth, baseline + 3, max(1, (end - start) * charWidth), 2)
        }
    }

    private fun drawFoldedLine(
        g2: Graphics2D,
        visualRow: VisualRow,
        gutterWidth: Int,
        baseline: Int,
        charWidth: Int,
    ) {
        val summary = foldedSummary(visualRow, charWidth, gutterWidth)
        var drawX = gutterWidth
        if (summary.prefix.isNotEmpty()) {
            drawHighlightedText(g2, summary.prefix, drawX, baseline)
            drawX += g2.fontMetrics.stringWidth(summary.prefix)
        }
        val markerWidth = g2.fontMetrics.stringWidth("...")
        val markerTop = baseline - g2.fontMetrics.ascent
        g2.color = palette.foldMarkerBackground
        g2.fillRect(drawX, markerTop, markerWidth, g2.fontMetrics.height)
        g2.color = palette.foldMarker
        g2.drawString("...", drawX, baseline)
        drawX += markerWidth
        if (summary.suffix.isNotEmpty()) {
            drawHighlightedText(g2, summary.suffix, drawX, baseline)
        }
    }

    private fun drawSelection(
        g2: Graphics2D,
        visualRow: VisualRow,
        row: Int,
        lineHeight: Int,
        charWidth: Int,
        gutterWidth: Int,
    ) {
        selectionRanges().forEach { range ->
            val lineIndex = visualRow.lineIndex
            if (lineIndex !in range.first.line..range.second.line) return@forEach
            val start = if (lineIndex == range.first.line) range.first.column else 0
            val end = if (lineIndex == range.second.line) range.second.column else lines[lineIndex].length
            val visibleStart = start.coerceAtLeast(visualRow.startColumn)
            val visibleEnd = end.coerceAtMost(visualRow.endColumn)
            if (visibleEnd <= visibleStart) return@forEach
            g2.color = palette.selection
            g2.fillRect(
                gutterWidth + (visibleStart - visualRow.startColumn) * charWidth,
                row * lineHeight,
                max(1, (visibleEnd - visibleStart) * charWidth),
                lineHeight,
            )
        }
    }

    private fun drawDiagnostics(
        g2: Graphics2D,
        visualRow: VisualRow,
        row: Int,
        lineHeight: Int,
        gutterWidth: Int,
        charWidth: Int,
    ) {
        val lineIndex = visualRow.lineIndex
        val diagnostic = diagnostics.firstOrNull { it.line == lineIndex + 1 } ?: return
        g2.color = when (diagnostic.severity) {
            DiagnosticSeverity.Error -> palette.diagnosticError
            DiagnosticSeverity.Warning -> palette.diagnosticWarning
            DiagnosticSeverity.Info -> palette.diagnosticInfo
        }
        val column = (diagnostic.column ?: 1).coerceAtLeast(1) - 1
        if (column in visualRow.startColumn until visualRow.endColumn) {
            val x = gutterWidth + (column - visualRow.startColumn) * charWidth
            val y = row * lineHeight + lineHeight - 3
            g2.fillRect(x, y, charWidth.coerceAtLeast(4), 2)
        }
    }

    private fun drawCaret(
        g2: Graphics2D,
        metrics: FontMetrics,
        lineHeight: Int,
        charWidth: Int,
        gutterWidth: Int,
        visibleRows: Int,
        visualRows: List<VisualRow>,
    ) {
        if (!hasFocus() || !cursorVisible) return
        g2.color = palette.caret
        cursorStates().forEach { state ->
            val visualIndex = visualRows.indexOfCaret(state.caret)
            val row = visualIndex - scrollVisualRow
            if (row !in 0 until visibleRows) return@forEach
            val segment = visualRows[visualIndex]
            val col = state.caret.column - segment.startColumn
            val x = gutterWidth + col * charWidth
            val y = row * lineHeight + 2
            g2.fillRect(x, y, 2, metrics.height - 4)
        }
    }

    private class VariableCompletionContext(val nameStart: Int, val prefix: String, val closed: Boolean)

    /** Set when the caret is inside an unclosed `{{name` on its line: where the name starts, what was typed and whether `}}` follows. */
    private fun variableCompletionContext(): VariableCompletionContext? {
        if (variableHook == null) return null
        val line = lines.getOrNull(caret.line) ?: return null
        val before = line.take(caret.column)
        val open = before.lastIndexOf("{{")
        if (open < 0 || before.lastIndexOf("}}") > open) return null
        val typed = before.substring(open + 2)
        if (typed.any { it == '{' || it == '}' }) return null
        val lead = typed.length - typed.trimStart().length
        return VariableCompletionContext(open + 2 + lead, typed.trimStart(), line.substring(caret.column).trimStart().startsWith("}}"))
    }

    private class VariableRef(val line: Int, val start: Int, val end: Int, val name: String) {
        val key get() = Triple(line, start, end)
    }

    private fun variableRefs(line: Int): List<VariableRef> {
        val hook = variableHook ?: return emptyList()
        val text = lines.getOrNull(line) ?: return emptyList()
        if (!text.contains("{{")) return emptyList()
        return hook.pattern.findAll(text).mapNotNull { m ->
            val name = m.groupValues.getOrNull(1)?.trim().orEmpty()
            if (name.isEmpty()) null else VariableRef(line, m.range.first, m.range.last + 1, name)
        }.toList()
    }

    /** The reference strictly under [point] (the pointer must be over its characters), or null. */
    private fun variableRefAtPoint(point: Point): VariableRef? {
        val metrics = getFontMetrics(editorFont)
        val charWidth = max(1, metrics.charWidth('M'))
        if (point.x < gutterWidth(metrics, charWidth) || point.y < pinnedHeaderHeight(metrics)) return null
        val position = positionAt(point)
        return variableRefs(position.line).firstOrNull { position.column >= it.start && position.column < it.end }
    }

    private fun anchorOf(ref: VariableRef): java.awt.Rectangle {
        val metrics = getFontMetrics(editorFont)
        val charWidth = max(1, metrics.charWidth('M'))
        val lineHeight = metrics.height.coerceAtLeast(1)
        val gutter = gutterWidth(metrics, charWidth)
        val rows = visualRows(metrics, charWidth, gutter)
        val index = rows.indexOfCaret(BufferPosition(ref.line, ref.start))
        val row = rows[index]
        val x = gutter + (ref.start - row.startColumn) * charWidth
        val y = pinnedHeaderHeight(metrics) + (index - scrollVisualRow) * lineHeight
        val width = (min(ref.end, row.endColumn) - ref.start).coerceAtLeast(1) * charWidth
        return java.awt.Rectangle(x, y, width, lineHeight)
    }

    private fun activate(ref: VariableRef, trigger: VariableTrigger) {
        val base = offsetFor(BufferPosition(ref.line, 0))
        onVariableActivated?.invoke(VariableActivation(ref.name, anchorOf(ref), trigger, base + ref.start, base + ref.end))
    }

    private fun activateVariableAt(point: Point, trigger: VariableTrigger): Boolean {
        val ref = variableRefAtPoint(point) ?: return false
        activate(ref, trigger)
        return true
    }

    private fun activateVariableAtCaret(): Boolean {
        val ref = variableRefs(caret.line).firstOrNull { caret.column >= it.start && caret.column <= it.end } ?: return false
        activate(ref, VariableTrigger.Key)
        return true
    }

    private fun trackVariableHover(point: Point) {
        val ref = variableRefAtPoint(point)
        if (ref == null) {
            if (variableHoverKey != null) { variableHoverKey = null; variableHoverTimer.stop(); onVariableHoverEnded?.invoke() }
            return
        }
        if (ref.key == variableHoverKey) return
        variableHoverKey = ref.key
        variableHoverTimer.restart()
    }

    private fun fireVariableHover() {
        val key = variableHoverKey ?: return
        if (mouseDown) return
        val ref = variableRefs(key.first).firstOrNull { it.key == key } ?: return
        activate(ref, VariableTrigger.Hover)
    }

    private fun resolveHoverInfo() {
        val point = hoverPoint ?: return
        val position = hoverPosition ?: return
        if (position != positionAt(point)) return
        val variable = variableAt(position)
        if (variable != null && onVariableActivated != null) return
        val symbol = variable ?: symbolAt(position)
        if (symbol.isBlank()) return
        hoverInfo = onHoverInfoRequested?.invoke(
            HoverRequest(
                context = context,
                languageId = languageId,
                symbol = symbol,
                isVariable = variable != null,
                cursorOffset = offsetFor(position),
                fullText = buffer.text(),
            ),
        )
        repaint()
    }

    private fun clearHover() {
        typeHoverTimer.stop()
        variableHoverTimer.stop()
        variableHoverKey = null
        if (hoverPoint == null && hoverPosition == null && hoverInfo == null) return
        hoverPoint = null
        hoverPosition = null
        hoverInfo = null
        repaint()
    }

    /** Name inside a `{{variable}}` reference under [position], if any (and a hook is installed). */
    private fun variableAt(position: BufferPosition): String? {
        val hook = variableHook ?: return null
        val line = lines.getOrNull(position.line) ?: return null
        return hook.pattern.findAll(line)
            .firstOrNull { position.column >= it.range.first && position.column <= it.range.last + 1 }
            ?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun symbolAt(position: BufferPosition): String {
        val line = lines.getOrNull(position.line).orEmpty()
        if (line.isEmpty()) return ""
        val probe = when {
            position.column in line.indices && line[position.column].isWordChar() -> position.column
            position.column > 0 && line[position.column - 1].isWordChar() -> position.column - 1
            else -> return ""
        }
        var start = probe
        var end = probe + 1
        while (start > 0 && line[start - 1].isWordChar()) start--
        while (end < line.length && line[end].isWordChar()) end++
        return line.substring(start, end)
    }

    private fun drawHoverPopup(g2: Graphics2D, metrics: FontMetrics, lineHeight: Int) {
        val info = hoverInfo ?: return
        val point = hoverPoint ?: return
        val maxContentWidth = max(220, min(width - 24, 620))
        val maxChars = max(24, maxContentWidth / max(1, metrics.charWidth('M')))
        val bodyLines = info.body.lines().flatMap { line -> wrapForHover(line, maxChars) }.ifEmpty { listOf("") }
        val allLines = listOf(info.title) + bodyLines
        val popupWidth = allLines.maxOf { metrics.stringWidth(it) }
            .plus(20)
            .coerceIn(220, maxContentWidth)
        val popupHeight = (bodyLines.size + 1) * lineHeight + 14
        val x = point.x.coerceIn(4, max(4, width - popupWidth - 4))
        val bodyPointY = (point.y - pinnedHeaderHeight(metrics)).coerceAtLeast(0)
        val y = (bodyPointY + lineHeight).coerceIn(4, max(4, bodyHeight() - popupHeight - 4))
        g2.color = palette.popupBackground
        g2.fillRoundRect(x, y, popupWidth, popupHeight, 6, 6)
        g2.color = palette.popupBorder
        g2.drawRoundRect(x, y, popupWidth, popupHeight, 6, 6)
        g2.color = palette.popupTitle
        g2.drawString(info.title, x + 10, y + metrics.ascent + 5)
        g2.color = palette.popupDetail
        bodyLines.forEachIndexed { index, line ->
            g2.drawString(line, x + 10, y + (index + 2) * lineHeight + 5)
        }
    }

    private fun wrapForHover(value: String, maxChars: Int): List<String> {
        if (value.length <= maxChars) return listOf(value)
        val words = value.split(Regex("\\s+"))
        val lines = mutableListOf<String>()
        var current = ""
        words.forEach { word ->
            val next = if (current.isBlank()) word else "$current $word"
            if (next.length > maxChars && current.isNotBlank()) {
                lines += current
                current = word
            } else {
                current = next
            }
        }
        if (current.isNotBlank()) lines += current
        return lines
    }

    private fun drawCompletionPopup(
        g2: Graphics2D,
        metrics: FontMetrics,
        lineHeight: Int,
        charWidth: Int,
        gutterWidth: Int,
        visibleRows: Int,
        visualRows: List<VisualRow>,
    ) {
        if (completionItems.isEmpty()) return
        val geometry = completionPopupGeometry(metrics, lineHeight, charWidth, gutterWidth, visibleRows, visualRows) ?: return
        val x = geometry.x
        val y = geometry.y
        val popupWidth = geometry.width
        val popupHeight = geometry.height
        val labelColumnWidth = geometry.labelColumnWidth
        val detailX = x + 14 + labelColumnWidth + 16
        val visibleItems = completionItems
            .drop(completionScrollOffset)
            .take(geometry.visibleItemCount)
        g2.color = palette.popupBackground
        g2.fillRect(x, y, popupWidth, popupHeight)
        g2.color = palette.popupBorder
        g2.drawRect(x, y, popupWidth, popupHeight)
        visibleItems.forEachIndexed { visibleIndex, item ->
            val index = completionScrollOffset + visibleIndex
            val rowY = y + 3 + visibleIndex * lineHeight
            if (index == completionIndex) {
                g2.color = palette.completionSelection
                g2.fillRect(x + 1, rowY, popupWidth - 2, lineHeight)
            }
            g2.color = semanticColorFor(item.label) ?: palette.defaultText
            g2.drawString(item.label.take(72), x + 8, rowY + metrics.ascent)
            if (item.detail.isNotBlank()) {
                g2.color = palette.popupDetail
                g2.drawString(item.detail.take(84), detailX, rowY + metrics.ascent)
            }
        }
        drawCompletionScrollbar(g2, geometry)
    }

    private fun semanticColorFor(label: String): Color? =
        semanticIdentifierColors.entries.firstOrNull { (name, _) ->
            label == name || label.startsWith("$name.") || label.startsWith("$name(")
        }?.value

    private fun drawCompletionScrollbar(g2: Graphics2D, geometry: CompletionPopupGeometry) {
        if (completionItems.size <= geometry.visibleItemCount) return
        val trackX = geometry.x + geometry.width - 7
        val trackY = geometry.y + 3
        val trackHeight = geometry.visibleItemCount * geometry.lineHeight
        val thumbHeight = max(12, trackHeight * geometry.visibleItemCount / completionItems.size)
        val maxOffset = maxCompletionScrollOffset()
        val thumbTravel = (trackHeight - thumbHeight).coerceAtLeast(1)
        val thumbY = trackY + if (maxOffset == 0) 0 else thumbTravel * completionScrollOffset / maxOffset
        g2.color = palette.scrollbarTrack
        g2.fillRect(trackX, trackY, 4, trackHeight)
        g2.color = palette.scrollbarThumb
        g2.fillRect(trackX, thumbY, 4, thumbHeight)
    }

    private fun drawEditorStatus(g2: Graphics2D, metrics: FontMetrics) {
        val text = "${languageId.ifBlank { LanguageProfiles.PLAIN }}  ${caret.line + 1}:${caret.column + 1}${if (readOnly) "  read-only" else ""}"
        g2.color = palette.mutedText
        g2.drawString(text, width - metrics.stringWidth(text) - 10, height - 8)
    }

    private fun positionAt(point: Point): BufferPosition {
        val metrics = getFontMetrics(editorFont)
        val charWidth = max(1, metrics.charWidth('M'))
        val lineHeight = metrics.height.coerceAtLeast(1)
        val gutter = gutterWidth(metrics, charWidth)
        val visualRows = visualRows(metrics, charWidth, gutter)
        val bodyY = (point.y - pinnedHeaderHeight(metrics)).coerceAtLeast(0)
        val visualIndex = (scrollVisualRow + bodyY / lineHeight).coerceIn(0, visualRows.lastIndex)
        val visualRow = visualRows[visualIndex]
        val column = (visualRow.startColumn + ((point.x - gutter).coerceAtLeast(0) / charWidth))
            .coerceIn(visualRow.startColumn, visualRow.endColumn)
        return BufferPosition(visualRow.lineIndex, column)
    }

    private fun visibleRowCount(): Int =
        max(
            1,
            (height - pinnedHeaderHeight(getFontMetrics(editorFont))) /
                getFontMetrics(editorFont).height.coerceAtLeast(1),
        )

    private fun pinnedHeaderHeight(metrics: FontMetrics): Int =
        if (pinnedHeader.isBlank()) 0 else metrics.height

    private fun bodyHeight(): Int =
        (height - pinnedHeaderHeight(getFontMetrics(editorFont))).coerceAtLeast(1)

    private fun gutterWidth(metrics: FontMetrics, charWidth: Int): Int =
        (lines.size + 1).toString().length * charWidth + charWidth * 4

    private fun foldMarkerX(label: String, metrics: FontMetrics, charWidth: Int): Int =
        charWidth * 2 + metrics.stringWidth(label) + max(2, charWidth / 3)

    private fun visualRows(metrics: FontMetrics, charWidth: Int, gutterWidth: Int): RowIndex {
        val usable = if (width > 0) width else preferredSize.width
        val wrapColumns = max(1, (usable - gutterWidth - charWidth) / charWidth)
        rowIndexCache?.let { if (it.wrapColumns == wrapColumns) return it }
        foldRanges()
        val collapsed = HashMap<Int, Int>()
        for (start in collapsedFoldStarts) foldStartMap[start]?.let { collapsed[start] = it.endLine }
        return RowIndex(buffer, wrapColumns, collapsed).also { rowIndexCache = it }
    }

    private fun invalidateLayout() {
        rowIndexCache = null
    }

    // ---- folds ---------------------------------------------------------------------------------

    private fun foldingDisabled(): Boolean = buffer.length > limits.foldMaxChars

    private fun foldsAreAsync(): Boolean = buffer.length > limits.syncFoldMaxChars

    private fun foldRanges(): List<FoldRange> {
        foldRangesCache?.let { return it }
        if (foldingDisabled()) {
            foldRangesCache = emptyList()
            foldStartMap = emptyMap()
            return emptyList()
        }
        val ranges = computeFoldRanges()
        setFolds(ranges)
        return ranges
    }

    private fun computeFoldRanges(): List<FoldRange> =
        FoldingEngine.compute(buffer.asList, LanguageProfiles.get(languageId).fold)

    private fun setFolds(ranges: List<FoldRange>) {
        foldRangesCache = ranges
        val map = HashMap<Int, FoldRange>(ranges.size * 2)
        for (f in ranges) {
            val prev = map[f.startLine]
            if (prev == null || f.endLine > prev.endLine) map[f.startLine] = f
        }
        foldStartMap = map
    }

    /** Discard folds (e.g. new document or language) and recompute lazily or in the background. */
    private fun invalidateFoldsFull() {
        foldGeneration++
        foldRecomputeTimer.stop()
        invalidateLayout()
        foldStartMap = emptyMap()
        if (foldingDisabled()) {
            foldRangesCache = emptyList()
        } else if (foldsAreAsync()) {
            foldRangesCache = emptyList()
            scheduleAsyncFolds()
        } else {
            foldRangesCache = null
        }
    }

    private fun scheduleAsyncFolds() {
        if (foldingDisabled()) return
        val generation = ++foldGeneration
        val snapshot = buffer.snapshotLines()
        val rules = LanguageProfiles.get(languageId).fold
        FOLD_EXECUTOR.execute {
            val result = runCatching { FoldingEngine.compute(snapshot, rules) }.getOrNull() ?: return@execute
            SwingUtilities.invokeLater {
                if (generation == foldGeneration) {
                    setFolds(result)
                    invalidateLayout()
                    repaint()
                }
            }
        }
    }

    /** Called by [TextBuffer] after every splice. Keeps layout, collapsed folds and fold ranges consistent. */
    private fun onBufferSplice(splice: Splice) {
        val start = splice.startLine
        val removed = splice.oldLines.size
        val inserted = splice.newLines.size
        val cached = rowIndexCache
        if (cached == null || removed != inserted || !sameRowCounts(cached.wrapColumns, splice)) rowIndexCache = null
        if (removed != inserted) remapCollapsed(start, removed, inserted)
        if (foldsAreAsync() && !foldingDisabled()) {
            if (removed != inserted) remapFoldRanges(start, removed, inserted)
            foldRecomputeTimer.restart()
        } else {
            foldRangesCache = null
            foldStartMap = emptyMap()
        }
    }

    /** True if replacing the lines left every line's wrapped row count unchanged, so the row index is still valid. */
    private fun sameRowCounts(wrap: Int, splice: Splice): Boolean {
        val w = wrap.coerceAtLeast(1)
        fun rows(len: Int) = if (len == 0) 1 else (len + w - 1) / w
        for (i in splice.oldLines.indices) {
            if (rows(splice.oldLines[i].length) != rows(splice.newLines[i].length)) return false
        }
        return true
    }

    private fun mapLine(x: Int, start: Int, removed: Int, inserted: Int): Int = when {
        x < start -> x
        x >= start + removed -> x + inserted - removed
        inserted == 0 -> -1
        else -> min(x, start + inserted - 1)
    }

    private fun remapCollapsed(start: Int, removed: Int, inserted: Int) {
        if (collapsedFoldStarts.isEmpty()) return
        val mapped = collapsedFoldStarts.map { mapLine(it, start, removed, inserted) }.filter { it >= 0 }
        collapsedFoldStarts.clear()
        collapsedFoldStarts.addAll(mapped)
    }

    private fun remapFoldRanges(start: Int, removed: Int, inserted: Int) {
        val old = foldRangesCache ?: return
        val out = ArrayList<FoldRange>(old.size)
        for (f in old) {
            val s = mapLine(f.startLine, start, removed, inserted)
            val e = mapLine(f.endLine, start, removed, inserted)
            if (s >= 0 && e > s) out += FoldRange(s, e)
        }
        setFolds(out)
    }

    private fun foldRangeStartingAt(lineIndex: Int): FoldRange? {
        foldRanges()
        return foldStartMap[lineIndex]
    }

    /** Outermost collapsed fold hiding [line] (strictly inside it), if any. */
    private fun collapsedFoldContaining(line: Int): FoldRange? {
        foldRanges()
        var best: FoldRange? = null
        for (start in collapsedFoldStarts) {
            val f = foldStartMap[start] ?: continue
            if (line in (f.startLine + 1)..f.endLine && (best == null || f.startLine < best.startLine)) best = f
        }
        return best
    }

    /** Expand folds until [line] is visible. */
    private fun revealLine(line: Int) {
        var guard = 0
        while (guard++ < 10_000) {
            if (visualRowsForCurrentViewport().isLineVisible(line)) return
            val fold = collapsedFoldContaining(line) ?: return
            collapsedFoldStarts.remove(fold.startLine)
            invalidateLayout()
        }
    }

    private fun foldedSummary(visualRow: VisualRow, charWidth: Int, gutterWidth: Int): FoldedSummary {
        val firstLine = lines[visualRow.lineIndex].trimEnd()
        val lastLine = lines[visualRow.foldedEndLine].trimStart()
        val availableCharacters = ((width - gutterWidth) / charWidth).coerceAtLeast(5)
        val fullCharacters = firstLine.length + lastLine.length + 5
        if (fullCharacters <= availableCharacters) {
            return FoldedSummary(
                prefix = firstLine.takeIf(String::isNotEmpty)?.let { "$it " }.orEmpty(),
                suffix = lastLine.takeIf(String::isNotEmpty)?.let { " $it" }.orEmpty(),
            )
        }
        val contentCharacters = (availableCharacters - 3).coerceAtLeast(0)
        val prefixCharacters = contentCharacters / 2
        val suffixCharacters = contentCharacters - prefixCharacters
        return FoldedSummary(
            prefix = firstLine.take(prefixCharacters).trimEnd()
                .takeIf(String::isNotEmpty)?.let { "$it " }.orEmpty(),
            suffix = lastLine.takeLast(suffixCharacters).trimStart()
                .takeIf(String::isNotEmpty)?.let { " $it" }.orEmpty(),
        )
    }

    private fun toggleFoldAt(point: Point): Boolean {
        val metrics = getFontMetrics(editorFont)
        val lineHeight = metrics.height.coerceAtLeast(1)
        val charWidth = max(1, metrics.charWidth('M'))
        val gutter = gutterWidth(metrics, charWidth)
        val bodyY = point.y - pinnedHeaderHeight(metrics)
        if (bodyY < 0) return false
        val rows = visualRows(metrics, charWidth, gutter)
        val rowIndex = (scrollVisualRow + bodyY / lineHeight).coerceIn(0, rows.lastIndex)
        val row = rows.getOrNull(rowIndex) ?: return false
        val fold = foldRangeStartingAt(row.lineIndex) ?: return false
        val label = (row.lineIndex + 1).toString().padStart((lines.size + 1).toString().length)
        val markerX = foldMarkerX(label, metrics, charWidth)
        val markerWidth = max(metrics.stringWidth("+"), metrics.stringWidth("-"))
        val markerRowY = (rowIndex - scrollVisualRow) * lineHeight
        val gutterMarker = Rectangle(
            markerX - 3,
            markerRowY,
            markerWidth + 8,
            lineHeight,
        ).contains(point.x, bodyY)
        val summaryMarker = if (row.foldedEndLine > row.lineIndex) {
            val summary = foldedSummary(row, charWidth, gutter)
            val markerX = gutter + metrics.stringWidth(summary.prefix)
            Rectangle(
                markerX,
                (rowIndex - scrollVisualRow) * lineHeight,
                metrics.stringWidth("..."),
                lineHeight,
            ).contains(point.x, bodyY)
        } else {
            false
        }
        if (!gutterMarker && !summaryMarker) return false

        if (!collapsedFoldStarts.add(fold.startLine)) {
            collapsedFoldStarts.remove(fold.startLine)
        }
        invalidateLayout()
        val collapsed = collapsedFoldStarts.contains(fold.startLine)
        if (collapsed) {
            cursorStates().forEach { state ->
                if (state.caret.line in (fold.startLine + 1)..fold.endLine) {
                    state.caret = BufferPosition(fold.startLine, lines[fold.startLine].length)
                }
                if (state.anchor?.line in (fold.startLine + 1)..fold.endLine) {
                    state.anchor = BufferPosition(fold.startLine, lines[fold.startLine].length)
                }
            }
        }
        ensureCaretVisible()
        notifyCursor()
        repaint()
        return true
    }

    private fun List<VisualRow>.indexOfCaret(position: BufferPosition): Int =
        (this as RowIndex).indexOfPosition(position.line, position.column)

    private fun maxScrollVisualRow(rows: List<VisualRow> = visualRowsForCurrentViewport()): Int =
        (rows.size - visibleRowCount()).coerceAtLeast(0)

    private fun visualRowsForCurrentViewport(): RowIndex {
        val metrics = getFontMetrics(editorFont)
        val charWidth = max(1, metrics.charWidth('M'))
        return visualRows(metrics, charWidth, gutterWidth(metrics, charWidth))
    }

    private fun selectedColumns(lineIndex: Int): IntRange? {
        val range = selectionRanges().firstOrNull { lineIndex in it.first.line..it.second.line } ?: return null
        val start = if (lineIndex == range.first.line) range.first.column else 0
        val end = if (lineIndex == range.second.line) range.second.column else lines[lineIndex].length
        return start..end
    }

    private fun primaryCursor(): CaretState {
        if (cursors.isEmpty()) cursors += CaretState(BufferPosition(0, 0))
        return cursors.first()
    }

    private fun selectWordAt(position: BufferPosition) {
        val line = lines[position.line]
        if (line.isEmpty()) {
            cursors.clear()
            cursors += CaretState(position)
            return
        }
        val index = position.column.coerceIn(0, line.length - 1)
        val probe = if (!line[index].isWordChar() && index > 0 && line[index - 1].isWordChar()) index - 1 else index
        if (!line[probe].isWordChar()) {
            cursors.clear()
            cursors += CaretState(position)
            return
        }
        var start = probe
        var end = probe + 1
        while (start > 0 && line[start - 1].isWordChar()) start--
        while (end < line.length && line[end].isWordChar()) end++
        cursors.clear()
        cursors += CaretState(BufferPosition(position.line, end), BufferPosition(position.line, start))
    }

    private fun selectionRange(): Pair<BufferPosition, BufferPosition>? {
        val anchor = selectionAnchor ?: return null
        if (anchor == caret) return null
        return if (anchor < caret) anchor to caret else caret to anchor
    }

    private fun selectionRange(state: CaretState): Pair<BufferPosition, BufferPosition>? {
        val anchor = state.anchor ?: return null
        if (anchor == state.caret) return null
        return if (anchor < state.caret) anchor to state.caret else state.caret to anchor
    }

    private fun selectionRanges(): List<Pair<BufferPosition, BufferPosition>> =
        cursorStates().mapNotNull { selectionRange(it) }

    private fun selectionText(): String {
        val ranges = selectionRanges()
        if (ranges.isEmpty()) return ""
        return ranges.joinToString("\n") { range ->
            if (range.first.line == range.second.line) {
                lines[range.first.line].substring(range.first.column, range.second.column)
            } else {
                val selected = mutableListOf<String>()
                selected += lines[range.first.line].substring(range.first.column)
                for (line in (range.first.line + 1) until range.second.line) selected += lines[line]
                selected += lines[range.second.line].substring(0, range.second.column)
                selected.joinToString("\n")
            }
        }
    }

    private fun currentPrefix(): String {
        val text = lines[caret.line].take(caret.column)
        return text.takeLastWhile { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' || it == '$' }
    }

    private fun offsetFor(position: BufferPosition): Int = buffer.offsetOf(position.line, position.column)

    private fun notifyTextChanged() {
        ensureCaretVisible()
        onChanged?.invoke(buffer.version)
        if (onTextChanged != null) {
            if (buffer.length > limits.syncNotifyMaxChars) {
                changeTimer.delay = limits.changeDebounceMs
                changeTimer.restart()
            } else {
                fireTextChanged()
            }
        }
        notifyCursor()
        repaint()
    }

    private fun fireTextChanged() {
        changeTimer.stop()
        onTextChanged?.invoke(buffer.text())
    }

    /** Deliver a pending debounced `onTextChanged` now (call before saving/reading text). */
    fun flushChanges() {
        if (changeTimer.isRunning) fireTextChanged()
    }

    private fun notifyCursor() {
        bracketPair = if (cursors.size == 1 && selectionAnchor == null) {
            BracketMatcher.find(buffer, caret.line, caret.column)
        } else {
            null
        }
        onCursorChanged?.invoke(EditorCursor(offsetFor(caret), caret.line + 1, caret.column + 1))
    }

    private fun ensureCaretVisible() {
        val visibleRows = visibleRowCount()
        val metrics = getFontMetrics(editorFont)
        val charWidth = max(1, metrics.charWidth('M'))
        val visualRows = visualRows(metrics, charWidth, gutterWidth(metrics, charWidth))
        val caretVisualRow = visualRows.indexOfCaret(caret)
        if (caretVisualRow < scrollVisualRow) scrollVisualRow = caretVisualRow
        if (caretVisualRow >= scrollVisualRow + visibleRows) scrollVisualRow = caretVisualRow - visibleRows + 1
        scrollVisualRow = scrollVisualRow.coerceIn(0, maxScrollVisualRow(visualRows))
    }

    private fun clamp(position: BufferPosition): BufferPosition {
        val line = position.line.coerceIn(0, lines.lastIndex)
        return BufferPosition(line, position.column.coerceIn(0, lines[line].length))
    }

    private fun hideCompletions() {
        completionItems = emptyList()
        completionIndex = 0
        completionScrollOffset = 0
    }

    private fun updateToolTip() {
        val diagnosticText = diagnostics.joinToString("\n") { "${it.severity}: ${it.message}" }
        toolTipText = diagnosticText.ifBlank { null }
    }

    private fun updateDiagnosticTooltip(point: Point) {
        val metrics = getFontMetrics(editorFont)
        val lineHeight = metrics.height
        val bodyY = point.y - pinnedHeaderHeight(metrics)
        if (bodyY < 0) {
            updateToolTip()
            return
        }
        val charWidth = max(1, metrics.charWidth('M'))
        val gutterWidth = gutterWidth(metrics, charWidth)
        if (point.x >= gutterWidth) {
            updateToolTip()
            return
        }
        val rows = visualRows(metrics, charWidth, gutterWidth)
        val row = bodyY / lineHeight
        val visualRow = rows.getOrNull(scrollVisualRow + row)
        val rowDiagnostics = visualRow?.let { visibleRow ->
            if (visibleRow.startColumn == 0) {
                diagnostics.filter { it.line == visibleRow.lineIndex + 1 }
            } else {
                emptyList()
            }
        }.orEmpty()
        if (rowDiagnostics.isEmpty()) {
            updateToolTip()
        } else {
            toolTipText = rowDiagnostics.joinToString("\n") { "${it.severity}: ${it.message}" }
        }
    }

    private fun cursorStates(): MutableList<CaretState> = cursors

    private fun cursorIndex(state: CaretState): Int = cursors.indexOfFirst { it === state }.coerceAtLeast(0)

    private fun toggleCursor(position: BufferPosition): Boolean {
        val existingIndex = cursors.indexOfFirst { it.caret == position && it.anchor == null }
        return if (existingIndex >= 0) {
            cursors.removeAt(existingIndex)
            if (cursors.isEmpty()) cursors += CaretState(position)
            true
        } else {
            cursors += CaretState(position)
            false
        }
    }

    private fun addAdjacentCursors(delta: Int) {
        val additions = cursorStates().mapNotNull { state ->
            val targetLine = (state.caret.line + delta).coerceIn(0, lines.lastIndex)
            val targetColumn = state.caret.column.coerceAtMost(lines[targetLine].length)
            val target = BufferPosition(targetLine, targetColumn)
            if (cursors.any { it.caret == target && it.anchor == null }) null else CaretState(target)
        }
        if (additions.isNotEmpty()) {
            cursors += additions
            normalizeCursors()
            ensureCaretVisible()
            notifyCursor()
            repaint()
        }
    }

    private fun deleteSelections(): Boolean {
        val plans = cursorStates().mapIndexedNotNull { index, state ->
            selectionRange(state)?.let { range ->
                EditPlan(index, offsetFor(range.first), offsetFor(range.second), "", offsetFor(range.first))
            }
        }
        if (plans.isEmpty()) return false
        applyPlans(plans)
        return true
    }

    private fun indentSelectedLines() {
        val selectedLines = selectionRanges()
            .flatMap { range -> (range.first.line..range.second.line).asSequence() }
            .toSet()
        if (selectedLines.isEmpty()) return
        val indent = " ".repeat(EditorSettings.indentSpaces)
        selectedLines.sortedDescending().forEach { lineIndex ->
            spliceRecorded(lineIndex, 1, listOf(indent + lines[lineIndex]))
        }
        cursors.replaceAll { state ->
            CaretState(
                caret = if (state.caret.line in selectedLines) {
                    state.caret.copy(column = state.caret.column + indent.length)
                } else {
                    state.caret
                },
                anchor = state.anchor?.let { anchor ->
                    if (anchor.line in selectedLines) anchor.copy(column = anchor.column + indent.length) else anchor
                },
            )
        }
        normalizeCursors()
        ensureCaretVisible()
    }

    private fun dedentSelectedLines() {
        val selectedLines = selectionRanges()
            .flatMap { range -> (range.first.line..range.second.line).asSequence() }
            .toSet()
        if (selectedLines.isEmpty()) return
        val removedByLine = mutableMapOf<Int, Int>()
        selectedLines.forEach { lineIndex ->
            val line = lines[lineIndex]
            val removed = when {
                line.startsWith("\t") -> 1
                else -> line.takeWhile { it == ' ' }.take(EditorSettings.indentSpaces).length
            }
            removedByLine[lineIndex] = removed
            if (removed > 0) {
                spliceRecorded(lineIndex, 1, listOf(line.drop(removed)))
            }
        }
        cursors.replaceAll { state ->
            CaretState(
                caret = if (state.caret.line in selectedLines) {
                    val removed = removedByLine[state.caret.line] ?: 0
                    state.caret.copy(column = (state.caret.column - removed).coerceAtLeast(0))
                } else {
                    state.caret
                },
                anchor = state.anchor?.let { anchor ->
                    if (anchor.line in selectedLines) {
                        val removed = removedByLine[anchor.line] ?: 0
                        anchor.copy(column = (anchor.column - removed).coerceAtLeast(0))
                    } else {
                        anchor
                    }
                },
            )
        }
        normalizeCursors()
        ensureCaretVisible()
    }

    private fun dedentCurrentLine() {
        val lineIndex = caret.line
        val line = lines[lineIndex]
        val removed = when {
            line.startsWith("\t") -> 1
            else -> line.takeWhile { it == ' ' }.take(EditorSettings.indentSpaces).length
        }
        if (removed <= 0) return
        spliceRecorded(lineIndex, 1, listOf(line.drop(removed)))
        cursors.replaceAll { state ->
            if (state.caret.line == lineIndex) {
                CaretState(
                    caret = state.caret.copy(column = (state.caret.column - removed).coerceAtLeast(0)),
                    anchor = state.anchor?.let { anchor ->
                        if (anchor.line == lineIndex) anchor.copy(column = (anchor.column - removed).coerceAtLeast(0)) else anchor
                    },
                )
            } else {
                state
            }
        }
        normalizeCursors()
        ensureCaretVisible()
    }

    private fun deleteBackwardSelectionAware(): Boolean = deleteSelections()

    private fun applyDeletion(planBuilder: (CaretState) -> EditPlan?) {
        val plans = cursorStates().mapIndexedNotNull { index, state ->
            planBuilder(state)?.copy(stateIndex = index)
        }
        if (plans.isEmpty()) return
        applyPlans(plans)
    }

    private fun applyMultiTextEdit(value: String, planBuilder: (CaretState) -> EditPlan?) {
        val plans = cursorStates().mapIndexedNotNull { index, state ->
            planBuilder(state)?.copy(stateIndex = index)
        }
        if (plans.isEmpty()) return
        applyPlans(plans)
    }

    private fun applyPlans(plans: List<EditPlan>) {
        if (plans.isEmpty()) return
        val sortedPlans = plans.sortedWith(compareByDescending<EditPlan> { it.startOffset }.thenByDescending { it.stateIndex })
        val deltasBefore = sortedPlans.associateWith { plan ->
            sortedPlans.filter { it.startOffset < plan.startOffset }.sumOf { it.replacement.length - (it.endOffset - it.startOffset) }
        }
        // Descending offsets: earlier offsets (and the cached line starts before them) stay valid.
        for (plan in sortedPlans) {
            undoLog.record(buffer.replaceRange(plan.startOffset, plan.endOffset, plan.replacement))
        }
        val updated = cursors.mapIndexed { index, state ->
            val plan = sortedPlans.firstOrNull { it.stateIndex == index }
            if (plan != null) {
                val finalOffset = plan.resultingCaretOffset + deltasBefore.getValue(plan)
                CaretState(positionFromOffset(finalOffset))
            } else {
                CaretState(clamp(state.caret), state.anchor?.let(::clamp))
            }
        }
        cursors.clear()
        cursors += updated
        normalizeCursors()
        ensureCaretVisible()
    }

    private fun normalizeCursors() {
        val unique = linkedMapOf<Pair<BufferPosition, BufferPosition?>, CaretState>()
        cursors.forEach { state ->
            unique[state.caret to state.anchor] = state
        }
        cursors.clear()
        cursors += unique.values
        if (cursors.isEmpty()) cursors += CaretState(BufferPosition(0, 0))
    }

    private fun positionFromOffset(offset: Int): BufferPosition {
        val p = buffer.positionOf(offset)
        return BufferPosition(p.line, p.column)
    }

    private fun lineStartOffset(line: Int): Int = buffer.lineStart(line)

    // ---- tokens ----------------------------------------------------------------------------------

    private fun plainMode(): Boolean = buffer.length > limits.highlightMaxChars

    /** Tokens of [line] in line coordinates; whole-line + cached, or per-segment for very long lines. */
    private fun tokensFor(line: String, from: Int, to: Int): List<SyntaxToken> {
        if (line.isEmpty() || plainMode()) return emptyList()
        if (line.length > limits.maxHighlightLineLength) {
            val a = from.coerceIn(0, line.length)
            val b = to.coerceIn(a, line.length)
            return RegexSyntaxHighlighter.highlightLine(
                languageId, line.substring(a, b), declarationSymbols, semanticIdentifierColors, palette.syntax, variableHook,
            ).map { SyntaxToken(it.start + a, it.endExclusive + a, it.color) }
        }
        tokenCache[line]?.let { return it }
        val tokens = RegexSyntaxHighlighter.highlightLine(
            languageId, line, declarationSymbols, semanticIdentifierColors, palette.syntax, variableHook,
        )
        tokenCache[line] = tokens
        return tokens
    }

    // ---- find / replace --------------------------------------------------------------------------

    /** Host hook: Ctrl+F / Ctrl+H pressed (e.g. show a [FindBar]). */
    var onFindRequested: (() -> Unit)? = null

    /** Cheap change notification carrying [version]; fires immediately even when `onTextChanged` is debounced. */
    var onChanged: ((Long) -> Unit)? = null

    /** Monotonic document version (bumps on every text change). */
    val version: Long get() = buffer.version

    val lineCount: Int get() = buffer.size

    /** Total visual rows (wrapped lines count several, a collapsed fold counts one). */
    val visualRowCount: Int get() = visualRowsForCurrentViewport().size

    /** First visible 0-based logical line. */
    val firstVisibleLine: Int
        get() = visualRowsForCurrentViewport().let { it[scrollVisualRow.coerceIn(0, max(0, it.size - 1))].lineIndex }

    /** First visible visual row (wrapped rows and collapsed folds count as one each). */
    val firstVisibleRow: Int get() = scrollVisualRow

    /** Scroll to a visual row (caret unchanged). Useful for single huge wrapped lines. */
    fun scrollToVisualRow(row: Int) {
        scrollVisualRow = row.coerceIn(0, maxScrollVisualRow(visualRowsForCurrentViewport()))
        repaint()
    }

    /** Scroll so that 0-based [line] is the first visible row (caret unchanged). */
    fun scrollToLine(line: Int) {
        revealLine(line.coerceIn(0, lines.lastIndex))
        val rows = visualRowsForCurrentViewport()
        scrollVisualRow = rows.firstRowOfLine(line).coerceIn(0, maxScrollVisualRow(rows))
        repaint()
    }

    /** True after [openReadOnly]/[openReadOnlyFile]: no undo, completion or symbol analysis. */
    val isLargeTextMode: Boolean get() = largeTextMode

    /** Set the active search (highlights matches in the viewport). `null` clears it. */
    fun setFindQuery(query: FindQuery?) {
        findQuery = query
        findCompiled = query?.let { TextSearch.compile(it) }
        currentMatch = null
        repaint()
    }

    /** Error text if the current query is an invalid regex. */
    fun findQueryError(): String? = findQuery?.let { TextSearch.validate(it) }

    /** Number of matches (stops counting at [limit]). */
    fun countMatches(limit: Int = 100_000): Int = findCompiled?.let { TextSearch.count(buffer, it, limit) } ?: 0

    fun findNext(): FindMatch? {
        val c = findCompiled ?: return null
        val from = selectionRange()?.second ?: caret
        return TextSearch.next(buffer, c, from.line, from.column)?.also(::selectMatch)
    }

    fun findPrevious(): FindMatch? {
        val c = findCompiled ?: return null
        val from = selectionRange()?.first ?: caret
        return TextSearch.previous(buffer, c, from.line, from.column)?.also(::selectMatch)
    }

    private fun selectMatch(m: FindMatch) {
        revealLine(m.line)
        cursors.clear()
        cursors += CaretState(caret = BufferPosition(m.line, m.end), anchor = BufferPosition(m.line, m.start))
        currentMatch = m
        ensureCaretVisible()
        notifyCursor()
        repaint()
    }

    /** Replace the selected match (if the selection is one) and move to the next. Returns true if replaced. */
    fun replaceCurrent(replacement: String): Boolean {
        val c = findCompiled ?: return false
        if (readOnly) return false
        val sel = selectionRange()
        if (sel != null && sel.first.line == sel.second.line) {
            val text = lines[sel.first.line]
            val s = sel.first.column
            val e = sel.second.column
            var isMatch = false
            c.forEachMatch(text, 0, text.length) { ms, me ->
                if (ms == s && me == e) { isMatch = true; false } else ms < s
            }
            if (isMatch) {
                val expanded = c.expand(text, s, e, replacement)
                edit { insertTextAtCursors(expanded) }
                findNext()
                return true
            }
        }
        findNext()
        return false
    }

    /** Replace every match in one undo step. Returns the number of replaced matches. */
    fun replaceAll(replacement: String): Int {
        val c = findCompiled ?: return 0
        if (readOnly) return 0
        val edits = TextSearch.replaceAll(buffer, c, replacement)
        if (edits.isEmpty()) return 0
        val total = TextSearch.count(buffer, c)
        edit {
            for (e in edits.asReversed()) spliceRecorded(e.line, 1, TextBuffer.splitLines(e.text))
            val clamped = cursors.map { CaretState(clamp(it.caret)) }
            cursors.clear()
            cursors += clamped
        }
        currentMatch = null
        return total
    }

    /** Text of the primary selection (empty if none). */
    fun selectedText(): String = selectionText()

    // ---- navigation / folding API ----------------------------------------------------------------

    fun setCaret(line: Int, column: Int = 0) {
        cursors.clear()
        cursors += CaretState(clamp(BufferPosition(line, column)))
        revealLine(caret.line)
        ensureCaretVisible()
        notifyCursor()
        repaint()
    }

    fun selectRange(startLine: Int, startColumn: Int, endLine: Int, endColumn: Int) {
        cursors.clear()
        cursors += CaretState(
            caret = clamp(BufferPosition(endLine, endColumn)),
            anchor = clamp(BufferPosition(startLine, startColumn)),
        )
        ensureCaretVisible()
        notifyCursor()
        repaint()
    }

    /** Move the caret to a 1-based [line] and center it in the viewport. */
    fun goToLine(line: Int) {
        val l = (line - 1).coerceIn(0, lines.lastIndex)
        revealLine(l)
        cursors.clear()
        cursors += CaretState(BufferPosition(l, 0))
        val rows = visualRowsForCurrentViewport()
        scrollVisualRow = (rows.firstRowOfLine(l) - visibleRowCount() / 2).coerceIn(0, maxScrollVisualRow(rows))
        notifyCursor()
        repaint()
    }

    /** Insert [text] at every caret (replacing selections) as one undoable edit. */
    fun insertText(text: String) {
        edit { insertTextAtCursors(text) }
    }

    /** Fold or unfold the region starting at 0-based [line]. Returns false if no fold starts there. */
    fun setFolded(line: Int, folded: Boolean): Boolean {
        val fold = foldRangeStartingAt(line) ?: return false
        if (folded) {
            collapsedFoldStarts.add(fold.startLine)
            moveCaretsOutOf(fold)
        } else {
            collapsedFoldStarts.remove(fold.startLine)
        }
        invalidateLayout()
        repaint()
        return true
    }

    /** Collapse every foldable region (nested ones are hidden by their outer region). Returns how many regions exist. */
    fun foldAll(): Int {
        val all = foldRanges()
        for (f in all) collapsedFoldStarts.add(f.startLine)
        cursorStates().forEach { state ->
            collapsedFoldContaining(state.caret.line)?.let { state.caret = BufferPosition(it.startLine, lines[it.startLine].length) }
            state.anchor?.let { a ->
                collapsedFoldContaining(a.line)?.let { state.anchor = BufferPosition(it.startLine, lines[it.startLine].length) }
            }
        }
        invalidateLayout()
        ensureCaretVisible()
        repaint()
        return all.size
    }

    /** If a caret/anchor sits inside a just-collapsed [fold], move it to the fold's first line; scroll only then. */
    private fun moveCaretsOutOf(fold: FoldRange) {
        var moved = false
        cursorStates().forEach { state ->
            if (state.caret.line in (fold.startLine + 1)..fold.endLine) {
                state.caret = BufferPosition(fold.startLine, lines[fold.startLine].length)
                moved = true
            }
            if (state.anchor?.line in (fold.startLine + 1)..fold.endLine) {
                state.anchor = BufferPosition(fold.startLine, lines[fold.startLine].length)
            }
        }
        if (moved) ensureCaretVisible()
    }

    fun unfoldAll() {
        collapsedFoldStarts.clear()
        invalidateLayout()
        repaint()
    }

    /** Number of fold regions found so far (background computation may still be running for huge docs). */
    fun foldCount(): Int = foldRanges().size

    /** Pretty-print the document if the language is JSON or XML/HTML. One undo step. Returns false if not applicable/invalid. */
    fun prettyPrint(): Boolean {
        if (readOnly) return false
        val formatted = when (languageId) {
            "json" -> Formatters.prettyJson(buffer.text())
            "xml", "html" -> Formatters.prettyXml(buffer.text())
            else -> null
        } ?: return false
        edit {
            spliceRecorded(0, buffer.size, TextBuffer.splitLines(formatted))
            cursors.clear()
            cursors += CaretState(BufferPosition(0, 0))
            scrollVisualRow = 0
        }
        return true
    }

    // ---- read-only large text ----------------------------------------------------------------------

    /** Show [text] read-only without undo/completion/symbol analysis (for large response bodies). */
    fun openReadOnly(text: String, languageId: String? = null) {
        largeTextMode = true
        readOnly = true
        languageId?.let(::setLanguage)
        resetDocument(TextBuffer.splitLines(text))
    }

    /** Stream a file into the viewer line by line (no giant intermediate string). */
    fun openReadOnlyFile(path: Path, languageId: String? = null) {
        val collected = ArrayList<String>()
        Files.newBufferedReader(path).use { r ->
            while (true) collected += r.readLine() ?: break
        }
        largeTextMode = true
        readOnly = true
        languageId?.let(::setLanguage)
        resetDocument(collected.ifEmpty { listOf("") })
    }

    // ---- find / bracket / scrollbar painting -----------------------------------------------------

    private val findColor = Color(0xe5, 0xc0, 0x7b, 0x55)
    private val findCurrentColor = Color(0xf0, 0x8c, 0x00, 0xaa)

    private fun drawFindMatches(
        g2: Graphics2D,
        visualRow: VisualRow,
        row: Int,
        lineHeight: Int,
        charWidth: Int,
        gutterWidth: Int,
    ) {
        val c = findCompiled ?: return
        if (visualRow.foldedEndLine > visualRow.lineIndex) return
        val line = lines[visualRow.lineIndex]
        val to = min(line.length, visualRow.endColumn + 256)
        val current = currentMatch
        c.forEachMatch(line, visualRow.startColumn, to) { s, e ->
            if (s >= visualRow.endColumn) return@forEachMatch false
            val visibleEnd = min(e, visualRow.endColumn)
            g2.color = if (current != null && current.line == visualRow.lineIndex && current.start == s) findCurrentColor else findColor
            g2.fillRect(
                gutterWidth + (s - visualRow.startColumn) * charWidth,
                row * lineHeight,
                max(1, (visibleEnd - s) * charWidth),
                lineHeight,
            )
            true
        }
    }

    private fun drawBrackets(
        g2: Graphics2D,
        visualRow: VisualRow,
        row: Int,
        lineHeight: Int,
        charWidth: Int,
        gutterWidth: Int,
    ) {
        val pair = bracketPair ?: return
        if (visualRow.foldedEndLine > visualRow.lineIndex) return
        g2.color = palette.caret
        fun mark(line: Int, column: Int) {
            if (line == visualRow.lineIndex && column >= visualRow.startColumn && column < visualRow.endColumn) {
                g2.drawRect(gutterWidth + (column - visualRow.startColumn) * charWidth, row * lineHeight, charWidth, lineHeight - 1)
            }
        }
        mark(pair.openLine, pair.openColumn)
        mark(pair.closeLine, pair.closeColumn)
    }

    /** `[thumbY, thumbHeight, trackHeight]` or null when everything fits. */
    private fun scrollbarGeometry(rows: List<VisualRow>): IntArray? {
        val total = rows.size
        val visible = visibleRowCount()
        if (total <= visible) return null
        val trackH = bodyHeight()
        val thumbH = max(24, (trackH.toLong() * visible / total).toInt()).coerceAtMost(trackH)
        val maxScroll = total - visible
        val thumbY = ((trackH - thumbH).toLong() * scrollVisualRow / maxScroll).toInt()
        return intArrayOf(thumbY, thumbH, trackH)
    }

    private fun drawScrollbar(g2: Graphics2D, rows: List<VisualRow>) {
        val g = scrollbarGeometry(rows) ?: return
        val x = width - scrollbarWidth
        g2.color = Color(palette.scrollbarTrack.red, palette.scrollbarTrack.green, palette.scrollbarTrack.blue, 0x80)
        g2.fillRect(x, 0, scrollbarWidth, g[2])
        g2.color = palette.scrollbarThumb
        g2.fillRect(x + 1, g[0], scrollbarWidth - 2, g[1])
    }

    private fun handleScrollbarPress(e: MouseEvent): Boolean {
        if (e.x < width - scrollbarWidth) return false
        val rows = visualRowsForCurrentViewport()
        val g = scrollbarGeometry(rows) ?: return false
        val y = e.y - pinnedHeaderHeight(getFontMetrics(editorFont))
        if (y in g[0] until g[0] + g[1]) {
            scrollbarDragOffset = y - g[0]
        } else {
            scrollbarDragOffset = g[1] / 2
            dragScrollbar(e.y)
        }
        return true
    }

    private fun dragScrollbar(mouseY: Int) {
        val rows = visualRowsForCurrentViewport()
        val g = scrollbarGeometry(rows) ?: return
        val y = mouseY - pinnedHeaderHeight(getFontMetrics(editorFont))
        val travel = (g[2] - g[1]).coerceAtLeast(1)
        val ratio = ((y - scrollbarDragOffset).toDouble() / travel).coerceIn(0.0, 1.0)
        scrollVisualRow = (ratio * maxScrollVisualRow(rows)).roundToInt()
        repaint()
    }

    private data class CompletionPopupGeometry(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val labelColumnWidth: Int,
        val lineHeight: Int,
        val visibleItemCount: Int,
    )

    private fun completionPopupGeometry(
        metrics: FontMetrics,
        lineHeight: Int,
        charWidth: Int,
        gutterWidth: Int,
        visibleRows: Int,
        visualRows: List<VisualRow> = visualRowsForCurrentViewport(),
    ): CompletionPopupGeometry? {
        if (completionItems.isEmpty()) return null
        val caretVisualRow = visualRows.indexOfCaret(caret)
        val segment = visualRows[caretVisualRow]
        val row = (caretVisualRow - scrollVisualRow + 1).coerceIn(0, visibleRows - 1)
        val col = (caret.column - segment.startColumn).coerceAtLeast(0)
        val labelColumnWidth = completionItems.maxOf { metrics.stringWidth(it.label.take(72)) }.coerceIn(150, 420)
        val detailColumnWidth = completionItems.maxOf { metrics.stringWidth(it.detail.take(84)) }.coerceIn(120, 440)
        val desiredWidth = labelColumnWidth + detailColumnWidth + 36
        val popupWidth = min(max(320, desiredWidth), max(320, width - gutterWidth - 16))
        val visibleItemCount = visibleCompletionRows(lineHeight)
        val popupHeight = visibleItemCount * lineHeight + 6
        val x = (gutterWidth + col * charWidth).coerceIn(0, max(0, width - popupWidth - 4))
        val y = (row * lineHeight).coerceIn(0, max(0, bodyHeight() - popupHeight - 4))
        return CompletionPopupGeometry(x, y, popupWidth, popupHeight, labelColumnWidth, lineHeight, visibleItemCount)
    }

    private fun completionIndexAt(point: Point): Int? {
        if (completionItems.isEmpty()) return null
        val metrics = getFontMetrics(editorFont)
        val charWidth = max(1, metrics.charWidth('M'))
        val lineHeight = metrics.height.coerceAtLeast(1)
        val gutter = gutterWidth(metrics, charWidth)
        val geometry = completionPopupGeometry(metrics, lineHeight, charWidth, gutter, visibleRowCount()) ?: return null
        val bodyPoint = Point(point.x, point.y - pinnedHeaderHeight(metrics))
        if (bodyPoint.x !in geometry.x..(geometry.x + geometry.width)) return null
        if (bodyPoint.y !in geometry.y..(geometry.y + geometry.height)) return null
        val index = completionScrollOffset + (bodyPoint.y - geometry.y - 3) / geometry.lineHeight
        return index.takeIf { it in completionItems.indices }
    }

    private fun visibleCompletionRows(lineHeight: Int = getFontMetrics(editorFont).height.coerceAtLeast(1)): Int {
        if (completionItems.isEmpty()) return 0
        val maxByHeight = ((bodyHeight() - 12) / lineHeight).coerceAtLeast(3)
        return min(completionItems.size, min(20, maxByHeight))
    }

    private fun maxCompletionScrollOffset(): Int =
        (completionItems.size - visibleCompletionRows()).coerceAtLeast(0)

    private fun ensureCompletionVisible() {
        val visibleRows = visibleCompletionRows()
        if (visibleRows <= 0) return
        if (completionIndex < completionScrollOffset) completionScrollOffset = completionIndex
        if (completionIndex >= completionScrollOffset + visibleRows) {
            completionScrollOffset = completionIndex - visibleRows + 1
        }
        completionScrollOffset = completionScrollOffset.coerceIn(0, maxCompletionScrollOffset())
    }

    private fun scrollCompletions(delta: Int) {
        if (delta == 0) return
        completionScrollOffset = (completionScrollOffset + delta).coerceIn(0, maxCompletionScrollOffset())
        completionIndex = completionIndex.coerceIn(
            completionScrollOffset,
            min(completionItems.lastIndex, completionScrollOffset + visibleCompletionRows() - 1),
        )
        repaint()
    }
}

private fun Char.isWordChar(): Boolean = isLetterOrDigit() || this == '_'

private val FOLD_EXECUTOR = Executors.newSingleThreadExecutor { r ->
    Thread(r, "lh-editor-folds").apply { isDaemon = true }
}
