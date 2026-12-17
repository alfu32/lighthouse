package lh.app

import java.awt.Point
import java.awt.Robot
import java.awt.event.InputEvent
import java.awt.event.KeyEvent

/** Real pointer input for the xvfb GUI tests: the events come from the X server, so Java's own click synthesis applies (MOUSE_CLICKED only without movement). */
class RobotInput {
    private val robot = Robot().apply { autoDelay = 0; isAutoWaitForIdle = false }

    fun idle() = robot.waitForIdle()

    fun moveTo(p: Point) { robot.mouseMove(p.x, p.y); idle() }

    /** Press at [p], optionally drift by [dx] pixels, release. */
    fun click(p: Point, dx: Int = 0, button: Int = InputEvent.BUTTON1_DOWN_MASK, clicks: Int = 1) {
        moveTo(p)
        // A multi-click is sent the way a hand does it: without waiting for the app to finish reacting to the first click.
        // Waiting for the event queue between the clicks (the first one may open a tab) can exceed the multi-click interval,
        // which is only 200 ms under xvfb.
        val wait = { if (clicks == 1) idle() else robot.delay(15) }
        repeat(clicks) {
            robot.mousePress(button); wait()
            if (dx != 0) { robot.mouseMove(p.x + dx, p.y); wait() }
            robot.mouseRelease(button); wait()
            if (dx != 0 && it < clicks - 1) { robot.mouseMove(p.x, p.y); wait() }
        }
    }

    /** Press at [from], release at [to] (a drag between two places). */
    fun dragClick(from: Point, to: Point) {
        moveTo(from)
        robot.mousePress(InputEvent.BUTTON1_DOWN_MASK); idle()
        robot.mouseMove(to.x, to.y); idle()
        robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK); idle()
    }

    fun key(code: Int) { robot.keyPress(code); robot.keyRelease(code); idle() }

    /** The pointer goes from [from] to [to] in [steps] small moves, [waitMs] apart (a hand-like, slow path; the total is steps * waitMs). */
    fun slowMove(from: Point, to: Point, steps: Int = 10, waitMs: Long = 60) {
        for (i in 1..steps) {
            robot.mouseMove(from.x + (to.x - from.x) * i / steps, from.y + (to.y - from.y) * i / steps); idle()
            Thread.sleep(waitMs)
        }
    }

    /** [code] pressed with the [modifiers] (e.g. KeyEvent.VK_CONTROL) held. */
    fun chord(code: Int, vararg modifiers: Int) {
        modifiers.forEach { robot.keyPress(it) }
        robot.keyPress(code); robot.keyRelease(code)
        modifiers.reversed().forEach { robot.keyRelease(it) }
        idle()
    }

    /** Types [text] key by key (letters, digits, space and a few punctuation marks of a US layout). */
    fun type(text: String) {
        for (ch in text) {
            val shift = ch.isUpperCase() || ch in "{}:_\"<>?|~!@#$%^&*()+"
            val code = when (ch) {
                '{', '[' -> KeyEvent.VK_OPEN_BRACKET; '}', ']' -> KeyEvent.VK_CLOSE_BRACKET
                ':', ';' -> KeyEvent.VK_SEMICOLON; '_', '-' -> KeyEvent.VK_MINUS
                '.' -> KeyEvent.VK_PERIOD; '/' -> KeyEvent.VK_SLASH; '\'' , '"' -> KeyEvent.VK_QUOTE
                '(' -> KeyEvent.VK_9; ')' -> KeyEvent.VK_0; ' ' -> KeyEvent.VK_SPACE
                else -> KeyEvent.getExtendedKeyCodeForChar(ch.lowercaseChar().code)
            }
            if (shift) robot.keyPress(KeyEvent.VK_SHIFT)
            robot.keyPress(code); robot.keyRelease(code)
            if (shift) robot.keyRelease(KeyEvent.VK_SHIFT)
            idle()
        }
    }
}
