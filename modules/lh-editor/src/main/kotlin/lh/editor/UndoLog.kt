package lh.editor

/** Caret + optional selection anchor, stored so undo/redo can restore the cursors. */
data class CaretSnap(val line: Int, val column: Int, val anchorLine: Int = -1, val anchorColumn: Int = -1) {
    val hasAnchor: Boolean get() = anchorLine >= 0
}

enum class EditKind { OTHER, TYPING, DELETING }

/** One user-visible undo step: the splices it applied and the cursors before/after. */
class UndoGroup(
    val kind: EditKind,
    val splices: MutableList<Splice>,
    val before: List<CaretSnap>,
    var after: List<CaretSnap>,
    var time: Long,
) {
    val cost: Long get() = splices.sumOf { it.charCost }
}

/**
 * Edit-log undo: stores only the lines touched by each edit (never a copy of the document).
 * Consecutive typing (or deleting) on one line within [coalesceMs] merges into one step, and the
 * merged splice keeps just the first "old" and last "new" line, so memory stays flat while typing.
 * The log is bounded by [maxGroups] and [maxChars].
 */
class UndoLog(
    private val maxGroups: Int = 500,
    private val maxChars: Long = 64L shl 20,
    private val coalesceMs: Long = 1000,
) {
    private val undo = ArrayDeque<UndoGroup>()
    private val redo = ArrayDeque<UndoGroup>()
    private var pending: UndoGroup? = null
    private var totalChars = 0L

    val undoSize: Int get() = undo.size
    val redoSize: Int get() = redo.size
    val canUndo: Boolean get() = undo.isNotEmpty()
    val canRedo: Boolean get() = redo.isNotEmpty()

    fun begin(kind: EditKind, before: List<CaretSnap>, now: Long) {
        pending = UndoGroup(kind, ArrayList(), before, before, now)
    }

    fun record(splice: Splice) {
        pending?.splices?.add(splice)
    }

    /** Finish the current step. Returns false (and records nothing) if no text changed. */
    fun commit(after: List<CaretSnap>, now: Long): Boolean {
        val group = pending ?: return false
        pending = null
        if (group.splices.isEmpty()) return false
        group.after = after
        group.time = now
        redo.clear()
        val last = undo.lastOrNull()
        if (last != null && group.kind != EditKind.OTHER && last.kind == group.kind &&
            now - last.time <= coalesceMs && last.after == group.before
        ) {
            totalChars -= last.cost
            for (s in group.splices) mergeInto(last, s)
            last.after = after
            last.time = now
            totalChars += last.cost
        } else {
            undo.addLast(group)
            totalChars += group.cost
        }
        while (undo.size > maxGroups || (totalChars > maxChars && undo.size > 1)) {
            totalChars -= undo.removeFirst().cost
        }
        return true
    }

    private fun mergeInto(group: UndoGroup, s: Splice) {
        val prev = group.splices.lastOrNull()
        if (prev != null && prev.startLine == s.startLine && prev.oldLines.size == 1 && prev.newLines.size == 1 &&
            s.oldLines.size == 1 && s.newLines.size == 1
        ) {
            group.splices[group.splices.lastIndex] = Splice(prev.startLine, prev.oldLines, s.newLines)
        } else {
            group.splices += s
        }
    }

    fun abort() { pending = null }

    fun popUndo(): UndoGroup? = undo.removeLastOrNull()?.also { totalChars -= it.cost }
    fun popRedo(): UndoGroup? = redo.removeLastOrNull()
    fun pushRedo(group: UndoGroup) { redo.addLast(group) }
    fun pushUndo(group: UndoGroup) { undo.addLast(group); totalChars += group.cost }

    fun clear() {
        undo.clear(); redo.clear(); pending = null; totalChars = 0
    }
}
