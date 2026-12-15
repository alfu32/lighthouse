package lh.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UndoLogTest {
    private val c0 = listOf(CaretSnap(0, 0))
    private fun typed(log: UndoLog, at: Long, from: String, to: String, before: List<CaretSnap>, after: List<CaretSnap>) {
        log.begin(EditKind.TYPING, before, at)
        log.record(Splice(0, listOf(from), listOf(to)))
        log.commit(after, at)
    }

    @Test fun typingCoalescesKeepingFirstOldAndLastNew() {
        val log = UndoLog()
        typed(log, 0, "", "a", c0, listOf(CaretSnap(0, 1)))
        typed(log, 100, "a", "ab", listOf(CaretSnap(0, 1)), listOf(CaretSnap(0, 2)))
        typed(log, 200, "ab", "abc", listOf(CaretSnap(0, 2)), listOf(CaretSnap(0, 3)))
        assertEquals(1, log.undoSize)
        val g = log.popUndo()!!
        assertEquals(1, g.splices.size)
        assertEquals(listOf(""), g.splices[0].oldLines)
        assertEquals(listOf("abc"), g.splices[0].newLines)
        assertEquals(c0, g.before)
        assertEquals(listOf(CaretSnap(0, 3)), g.after)
    }

    @Test fun pauseOrCaretJumpBreaksCoalescing() {
        val log = UndoLog(coalesceMs = 1000)
        typed(log, 0, "", "a", c0, listOf(CaretSnap(0, 1)))
        typed(log, 5000, "a", "ab", listOf(CaretSnap(0, 1)), listOf(CaretSnap(0, 2)))   // too late
        assertEquals(2, log.undoSize)
        typed(log, 5100, "ab", "abX", listOf(CaretSnap(0, 9)), listOf(CaretSnap(0, 10))) // caret moved
        assertEquals(3, log.undoSize)
    }

    @Test fun otherKindNeverMerges() {
        val log = UndoLog()
        for (t in 0L..2L) {
            log.begin(EditKind.OTHER, c0, t); log.record(Splice(0, listOf("a"), listOf("b"))); log.commit(c0, t)
        }
        assertEquals(3, log.undoSize)
    }

    @Test fun emptyEditRecordsNothingAndKeepsRedo() {
        val log = UndoLog()
        typed(log, 0, "", "a", c0, c0)
        val g = log.popUndo()!!; log.pushRedo(g)
        log.begin(EditKind.OTHER, c0, 1)
        assertFalse(log.commit(c0, 1))
        assertTrue(log.canRedo)
    }

    @Test fun newEditClearsRedo() {
        val log = UndoLog()
        typed(log, 0, "", "a", c0, c0)
        log.pushRedo(log.popUndo()!!)
        assertTrue(log.canRedo)
        typed(log, 10_000, "", "z", c0, c0)
        assertFalse(log.canRedo)
    }

    @Test fun boundedByGroupCountAndChars() {
        val log = UndoLog(maxGroups = 3, maxChars = 1_000_000)
        repeat(10) { i -> log.begin(EditKind.OTHER, c0, i.toLong()); log.record(Splice(0, listOf("a"), listOf("b"))); log.commit(c0, i.toLong()) }
        assertEquals(3, log.undoSize)
        val big = "x".repeat(600)
        val small = UndoLog(maxGroups = 100, maxChars = 1000)
        repeat(5) { i -> small.begin(EditKind.OTHER, c0, i.toLong()); small.record(Splice(0, listOf(big), listOf(big))); small.commit(c0, i.toLong()) }
        assertTrue(small.undoSize <= 2)
    }
}
