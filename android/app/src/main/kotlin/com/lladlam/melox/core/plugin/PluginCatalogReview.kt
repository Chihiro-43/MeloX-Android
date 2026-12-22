package com.lladlam.melox.core.plugin

/** A review is inert. Neither displaying it nor remembering a prior V1 origin implies consent. */
internal class PluginCatalogReview private constructor(
    val candidate: PluginArchiveReader.Package, private val adapters: Map<CatalogScope,CatalogReadAdapter>,
    private val expectedPublisher: String?,
) {
    val requested = CatalogApproval(candidate.manifest.catalogReads.map {
        it.bind(candidate.manifest.sourceId.value,candidate.archiveSha256)
    })
    val unknown: Set<CatalogScope> get() = requested.grants - adapters.keys
    val readyForExplicitReview: Boolean get() = unknown.isEmpty() && expectedPublisher != null && candidate.publisher?.fingerprint == expectedPublisher

    /** Confirmation must cover this exact archive and all and only the reviewed tuples.
     * No state is persisted by this transition. If any adapter is unavailable the old installation stays untouched. */
    fun confirm(confirmedArchive: String, confirmedPublisher: String, confirmed: CatalogApproval): PluginCatalogAdmission {
        require(candidate.archiveSha256 == confirmedArchive && confirmedPublisher == expectedPublisher && readyForExplicitReview &&
            requested.grants == confirmed.grants) { "PLUGIN_PERMISSION_APPROVAL_REQUIRED" }
        return PluginCatalogAdmission(candidate, confirmedPublisher, confirmed, requested, requested.grants.map(adapters::getValue))
    }
    companion object {
        fun open(archive: ByteArray, registry: Collection<CatalogReadAdapter>, expectedPublisher: String? = null): PluginCatalogReview {
            require(archive.size in 1..4*1024*1024)
            val candidate = PluginArchiveReader.inspect(archive.copyOf())
            require(candidate.integrityChecked && candidate.manifest.apiVersion == 2 && candidate.archiveSha256.matches(Regex("[0-9a-f]{64}")))
            val policies = registry.associateBy { it.scope }
            require(policies.size == registry.size)
            require(expectedPublisher == null || expectedPublisher.matches(Regex("[0-9a-f]{64}")))
            return PluginCatalogReview(candidate, policies, expectedPublisher)
        }
    }
}
