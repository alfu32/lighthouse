package lh.app.ui

import java.awt.Component
import java.awt.Toolkit
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JList

/**
 * A click the way a person with a hand-held mouse makes it. Java only delivers MOUSE_CLICKED when the pointer did not move at all
 * between press and release, and resets `clickCount` on any movement, so neither is usable for real input. This helper fires on
 * release of the primary button when the release lands on the same target as the press, and counts consecutive clicks itself
 * (same target, within the system multi-click interval) so a double-click survives a few pixels of movement.
 *
 * [target] identifies what is under the pointer (a row, a node, a cell); null means "nothing clickable here". The action gets the
 * release event, the click count (1, 2, ...) and the target. Popup triggers and clicks with Ctrl/Shift/Alt/Meta are ignored unless
 * [allowModifiers] is set.
 */
fun Component.onClick(allowModifiers: Boolean = false, target: (MouseEvent) -> Any? = { Unit }, action: (MouseEvent, Int, Any) -> Unit) {
    addMouseListener(object : MouseAdapter() {
        private var pressed: Any? = null
        private var lastTarget: Any? = null
        private var lastAt = 0L
        private var count = 0

        private fun plain(e: MouseEvent) =
            e.button == MouseEvent.BUTTON1 && !e.isPopupTrigger &&
                (allowModifiers || (e.modifiersEx and (MouseEvent.CTRL_DOWN_MASK or MouseEvent.SHIFT_DOWN_MASK or MouseEvent.ALT_DOWN_MASK or MouseEvent.META_DOWN_MASK)) == 0)

        override fun mousePressed(e: MouseEvent) { pressed = if (plain(e)) target(e) else null }

        override fun mouseReleased(e: MouseEvent) {
            val down = pressed ?: return
            pressed = null
            if (!plain(e)) return
            val up = target(e)
            if (up == null || up != down) { count = 0; lastTarget = null; return }
            count = if (lastTarget == up && e.`when` - lastAt <= multiClickMillis()) count + 1 else 1
            lastTarget = if (count >= 2) null else up   // clicks come in ones and twos: a quick third click starts a new pair
            lastAt = e.`when`
            action(e, count, up)
        }
    })
}

/** The system double-click interval in milliseconds (500 when the platform does not say). */
fun multiClickMillis(): Long = (Toolkit.getDefaultToolkit().getDesktopProperty("awt.multiClickInterval") as? Int)?.toLong()?.coerceAtLeast(200) ?: 500L

/** The index of the list row under the pointer, or null in empty space below the last row. */
fun JList<*>.indexAt(e: MouseEvent): Int? {
    val i = locationToIndex(e.point)
    if (i < 0) return null
    val b = getCellBounds(i, i) ?: return null
    return i.takeIf { b.contains(e.point) }
}
