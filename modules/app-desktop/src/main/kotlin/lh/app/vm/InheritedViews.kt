package lh.app.vm

import lh.model.AuthSpec
import lh.storage.CollectionConfig

/** Glue between the open workspace and the pure [InheritedView] computation. */
object InheritedViews {
    /** What [tab]'s request inherits, using the tab's unsaved draft for the request's own side (so overrides show immediately). */
    fun forTab(controller: AppController, tab: RequestTabModel): InheritedView {
        val oc = tab.collectionRoot?.let(controller.workspace::collection)
        val config = oc?.loaded?.config ?: CollectionConfig(name = "")
        val path = tab.path
        val folders = if (oc != null && path != null) oc.loaded.folderChain(path).map { it.path to it.meta } else emptyList()
        return InheritedView.compute(config, folders, tab.draft)
    }

    /** "Bearer token", "Basic auth as alice", "OAuth 2.0 (client_credentials)" … without ever showing secrets. */
    fun describeAuth(auth: AuthSpec): String = when (auth) {
        AuthSpec.Inherit -> "no auth (nothing configured)"
        AuthSpec.NoAuth -> "no auth"
        is AuthSpec.Basic -> "Basic auth" + auth.username.takeIf { it.isNotBlank() }?.let { " as $it" }.orEmpty()
        is AuthSpec.Bearer -> "Bearer token"
        is AuthSpec.ApiKey -> "API key" + auth.name.takeIf { it.isNotBlank() }?.let { " “$it” in ${auth.location}" }.orEmpty()
        is AuthSpec.OAuth2 -> "OAuth 2.0" + auth.config["grant_type"]?.let { " ($it)" }.orEmpty()
    }
}
