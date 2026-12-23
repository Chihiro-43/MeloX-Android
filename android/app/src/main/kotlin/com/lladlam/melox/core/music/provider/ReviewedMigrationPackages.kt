package com.lladlam.melox.core.music.provider

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.playback.LegacyPluginPlayback.Binding

/** Exact reviewed archive bytes only. Never derive trust from installed packages. */
internal object ReviewedMigrationPackages {
    private val archives = mapOf(
        // melox-local 1d5a10db, V1, no network domains. Legacy switches remain opt-in.
        MusicSource.Local to setOf("897ff5fc89fe30d63ebd6b45878c8fd8d6d7be3a6499ff337d05ace601914916"),
    )
    fun approved(source: MusicSource): Set<String> = archives[source].orEmpty()

    // A general QQ archive review does not prove that DelSonglist honors dirId outside
    // the favorites directory. Only include an exact archive after that behavior is verified.
    val qqOrdinaryPlaylistRemoval: Set<String> = emptySet()
    private fun catalog(source: MusicSource, suffix: String) = Binding(source, "org.melox.$suffix",
        Regex("[A-Za-z0-9_-]{1,128}"), approved(source), "legacy_guest_catalog")
    val standard = catalog(MusicSource.Kugou, "kugou")
    val lite = catalog(MusicSource.KugouLite, "kugou-lite")
    val qq = catalog(MusicSource.QQMusic, "qqmusic")
    val youtube = catalog(MusicSource.YouTubeMusic, "youtube-music")
    val jellyfinDelete = Binding(MusicSource.Jellyfin, "org.melox.jellyfin", Regex("[A-Za-z0-9_-]{1,128}"),
        approved(MusicSource.Jellyfin), "legacy_playlist_delete")
}
