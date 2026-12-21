package com.lladlam.melox.core.provider.kugou

import com.lladlam.melox.core.music.provider.PinnedCatalogWindow

/** Keep each edition and query on its first-page route; no account state is kept here. */
internal class KugouGuestSearchPages<P : Any> {
    private val window = PinnedCatalogWindow<Unit, P>()

    suspend fun <T : Any> read(
        query: String,
        page: Int,
        size: Int,
        selected: () -> P?,
        native: suspend () -> T,
        reviewed: suspend (P) -> T?,
    ): T = window.load(query, page, size, account = { Unit }, plugin = selected,
        native = { native() }, reviewed = { _, plugin -> reviewed(plugin) })
}
