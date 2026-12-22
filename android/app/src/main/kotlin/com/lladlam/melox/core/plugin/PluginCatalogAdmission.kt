package com.lladlam.melox.core.plugin

/** Provided only after separate installation review. No default policies, digests or adapters. */
internal class PluginCatalogAdmission(
    private val reviewed: PluginArchiveReader.Package, private val publisher: String, private val approved: CatalogApproval, private val requested: CatalogApproval, adapters: Collection<CatalogReadAdapter>,
) {
    private val adapters = adapters.toList()
    fun matches(plugin: PluginArchiveReader.Package) =
        plugin === reviewed && plugin.integrityChecked && plugin.manifest.apiVersion == 2 && plugin.publisher?.fingerprint == publisher
    fun open(plugin: PluginArchiveReader.Package, dispatch: PluginDispatch): PluginScopedCatalog {
        require(matches(plugin) && plugin.archiveSha256 == dispatch.archiveDigest)
        require(plugin.manifest.catalogReads.map { it.bind(plugin.manifest.sourceId.value, plugin.archiveSha256) }.toSet() ==
            requested.grants) { "PERMISSION_DENIED" }
        val capability = requireNotNull(dispatch.capability)
        return PluginScopedCatalog.open(plugin.manifest.apiVersion, plugin.manifest.sourceId.value, dispatch.archiveDigest,
            capability.wireName, dispatch.method, dispatch.arguments(), dispatch::isCurrent, approved, requested, adapters)
    }
}
