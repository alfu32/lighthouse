package lh.app.vm

import lh.model.KeyValue
import lh.vars.VariableContext
import lh.vars.VariableStack

/**
 * The variables visible while editing the settings of a collection or a folder: globals, the ACTIVE environment of the
 * collection, the collection's variables, the variables of the enclosing folders, and this scope's own *draft* variables
 * (so a variable that was just typed already counts as defined). Built with [VariableStack], the same assembly the request
 * preparer and the runner use, so highlighting here agrees with what a send would resolve.
 */
class ScopeVariables(private val controller: AppController, private val model: ScopeSettingsModel) {
    fun context(): VariableContext {
        val ws = controller.workspace
        val loaded = ws.collection(model.root)?.loaded
        val envName = ws.activeEnvironmentName(model.root)
        val env = controller.sessionVars.overlay(ws.loadActiveEnvironment(model.root), model.root.toString(), envName)
        val draft = model.draft.vars
        val outerFolders: List<KeyValue> =
            if (model.isCollection || loaded == null) emptyList()
            else loaded.folderChain(model.folderPath + "/x").filter { it.path != model.folderPath }.flatMap { it.meta.vars }
        return VariableStack.build(
            globals = controller.sessionVars.globals(),
            collection = if (model.isCollection) draft else loaded?.config?.vars.orEmpty(),
            environment = env?.vars.orEmpty(),
            folder = if (model.isCollection) emptyList() else outerFolders + draft,
            runtime = controller.sessionVars.runtime(),
        )
    }
}
