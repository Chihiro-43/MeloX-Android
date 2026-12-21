package com.lladlam.melox.core.provider.youtubemusic

import com.lladlam.melox.core.music.provider.PinnedCatalogWindow

internal data class YouTubePrivateListScope(val channelRevision: Long, val expired: Boolean, val catalogRevision: Long, val locale: String)

/** A channel's playlists, saved albums and followed artists each own an independent page run. */
internal class YouTubePrivateListPages<P : Any> {
    private val routes = PinnedCatalogWindow<YouTubePrivateListScope, P>()

    suspend fun <T : Any> read(shelf: String, page: Int, size: Int, scope: () -> YouTubePrivateListScope,
        selected: () -> P?, native: suspend () -> T, reviewed: suspend (P, () -> Boolean) -> T?): T {
        // These legacy widths exceed the reviewed RPC contract and have always been native.
        if (size > 100) {
            val before = scope()
            return native().also { check(scope() == before) { "YouTube Music 频道已切换，请刷新" } }
        }
        return routes.load(shelf, page, size, scope, selected, native = { native() },
            reviewed = { before, plugin -> reviewed(plugin) { scope() == before && selected() == plugin } },
        )
    }
}
