package lh.app.ui

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.awt.EventQueue
import javax.swing.SwingUtilities
import kotlin.coroutines.CoroutineContext

/** Runs coroutine continuations on the Swing event dispatch thread. */
object Edt : CoroutineDispatcher() {
    override fun isDispatchNeeded(context: CoroutineContext): Boolean = !EventQueue.isDispatchThread()
    override fun dispatch(context: CoroutineContext, block: Runnable) { SwingUtilities.invokeLater(block) }
}

/** Collects [this] on the EDT so view code never touches Swing from another thread. */
fun <T> Flow<T>.collectOnEdt(scope: CoroutineScope, action: (T) -> Unit): Job =
    scope.launch(Edt) { collect { action(it) } }
