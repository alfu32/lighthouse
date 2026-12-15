package lh.app.vm

import lh.vars.VariableContext

/**
 * The variables visible while editing the settings of a collection or a folder: globals, the ACTIVE environment of the
 * collection, the collection's variables, the variables of the enclosing folders, and this scope's own *draft* variables
 * (so a variable that was just typed already counts as defined). Delegates to [AppController.scopeVariableContext] (the single builder; the request
 * preparer and the runner use the same stack assembly), so highlighting here agrees with what a send would resolve.
 */
class ScopeVariables(private val controller: AppController, private val model: ScopeSettingsModel) {
    fun context(): VariableContext = controller.scopeVariableContext(model.root, model.folderPath.ifEmpty { null }, model.draft.vars)
}
