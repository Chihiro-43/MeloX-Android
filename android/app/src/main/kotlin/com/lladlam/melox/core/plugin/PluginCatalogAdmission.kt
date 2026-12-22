package com.lladlam.melox.core.plugin

/** Provided only after separate installation review. No default policies, digests or adapters. */
internal class PluginCatalogAdmission(
    private val approved: CatalogApproval, private val requested: CatalogApproval, adapters: Collection<CatalogReadAdapter>,
) {
    private val adapters = adapters.toList()
    fun open(plugin: PluginArchiveReader.Package, dispatch: PluginDispatch): PluginScopedCatalog {
        require(plugin.archiveSha256 == dispatch.archiveDigest && plugin.integrityChecked)
        val capability = requireNotNull(dispatch.capability)
        return PluginScopedCatalog.open(plugin.manifest.apiVersion, plugin.manifest.sourceId.value, dispatch.archiveDigest,
            capability.wireName, dispatch.method, dispatch.arguments(), dispatch::isCurrent, approved, requested, adapters)
    }
}
