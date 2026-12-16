package lh.app

import java.awt.Point
import java.awt.Robot
import java.awt.event.InputEvent

/** Real pointer input for the xvfb GUI tests: the events come from the X server, so Java's own click synthesis applies (MOUSE_CLICKED only without movement). */
class RobotInput {
    private val robot = Robot().apply { autoDelay = 0; isAutoWaitForIdle = false }

    fun idle() = robot.waitForIdle()

    fun moveTo(p: Point) { robot.mouseMove(p.x, p.y); idle() }

    /** Press at [p], optionally drift by [dx] pixels, release. */
    fun click(p: Point, dx: Int = 0, button: Int = InputEvent.BUTTON1_DOWN_MASK, clicks: Int = 1) {
        moveTo(p)
        repeat(clicks) {
            robot.mousePress(button); idle()
            if (dx != 0) { robot.mouseMove(p.x + dx, p.y); idle() }
            robot.mouseRelease(button); idle()
            if (dx != 0 && it < clicks - 1) { robot.mouseMove(p.x, p.y); idle() }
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
}
