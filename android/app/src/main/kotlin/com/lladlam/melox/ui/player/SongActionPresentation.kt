package com.lladlam.melox.ui.player

import com.lladlam.melox.core.music.model.MusicResourceId
import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.model.MusicTrack
import com.lladlam.melox.core.music.model.ProviderTrackMetadata
import com.lladlam.melox.core.plugin.PluginTrackLink

/** Data-only song-menu presentation. No provider lookup, account, or playback. */
internal fun songActionFallbackMetadata(identity: MusicResourceId): ProviderTrackMetadata = when (identity.sourceId.builtIn) {
    MusicSource.Kugou -> ProviderTrackMetadata.Kugou(hash = identity.value)
    MusicSource.Kuwo -> ProviderTrackMetadata.Kuwo(mid = identity.value.toLongOrNull() ?: 0L)
    else -> ProviderTrackMetadata.Empty
}

internal fun songActionShareText(track: MusicTrack, identity: MusicResourceId, untitled: String): String {
    val providerUrl = when (identity.sourceId.builtIn) {
        MusicSource.QQMusic -> "https://y.qq.com/n/ryqq/songDetail/${identity.value}"
        MusicSource.Kugou,
        MusicSource.KugouLite,
        MusicSource.Kuwo,
        MusicSource.Netease -> null
        MusicSource.AppleMusic -> "https://music.apple.com/song/${identity.value}"
        MusicSource.Bilibili -> identity.value.substringBefore(':').takeIf(String::isNotBlank)?.let {
            "https://www.bilibili.com/video/$it"
        }
        MusicSource.Spotify -> "https://open.spotify.com/track/${identity.value}"
        MusicSource.YouTubeMusic -> "https://music.youtube.com/watch?v=${identity.value}"
        MusicSource.Qishui -> "https://music.douyin.com/qishui/song/${identity.value}"
        MusicSource.Jellyfin -> null
        MusicSource.Local -> null
        null -> null
    }
    return buildString {
        append(track.title.ifBlank { untitled })
        if (track.artists.isNotEmpty()) append(" · ").append(track.artistText)
        providerUrl?.let { append('\n').append(it) }
        if (identity.sourceId.builtIn == null) append('\n').append(PluginTrackLink.create(identity, track.title))
    }
}
