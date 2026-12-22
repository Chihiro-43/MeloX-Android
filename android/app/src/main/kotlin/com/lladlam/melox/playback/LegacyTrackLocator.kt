package com.lladlam.melox.playback

import android.net.Uri
import com.lladlam.melox.core.music.model.*
import java.io.IOException

/** Historic locator payload. Parsing a locator grants no session, stream or filesystem access. */
internal object LegacyTrackLocator {
    private const val MeloXScheme = "melox"
    private const val ProviderTrackHost = "track"
    private const val QualityQuery = "qualityTier"
    private const val QQMediaMidQuery = "qqMediaMid"
    private const val QQNumericIdQuery = "qqNumericId"
    private const val KugouAlbumAudioIdQuery = "kgAlbumAudioId"
    private const val KugouAlbumIdQuery = "kgAlbumId"
    private const val AppleStorefrontQuery = "appleStorefront"
    private const val ApplePreviewUrlQuery = "applePreviewUrl"
    private const val SpotifyTitleQuery = "spotifyTitle"
    private const val SpotifyArtistsQuery = "spotifyArtists"
    private const val SpotifyDurationQuery = "spotifyDurationMs"
    private const val SpotifyIsrcQuery = "spotifyIsrc"
    private const val TrackTitleQuery = "trackTitle"
    private const val TrackArtistsQuery = "trackArtists"
    private const val TrackDurationQuery = "trackDurationMs"

    fun decode(uri: Uri, id: MusicResourceId): ProviderTrackMetadata = when (id.source) {
        MusicSource.Netease -> ProviderTrackMetadata.Netease(
            numericId = id.value.toLongOrNull()
                ?: throw IOException("Invalid NetEase track ID: ${id.value}"),
        )
        MusicSource.QQMusic -> ProviderTrackMetadata.QQMusic(
            songMid = id.value,
            mediaMid = uri.getQueryParameter(QQMediaMidQuery)?.takeIf(String::isNotBlank),
            numericSongId = uri.getQueryParameter(QQNumericIdQuery)?.toLongOrNull(),
        )
        MusicSource.Kugou,
        MusicSource.KugouLite,
        -> ProviderTrackMetadata.Kugou(
            hash = id.value,
            albumAudioId = uri.getQueryParameter(KugouAlbumAudioIdQuery)?.toLongOrNull(),
            albumId = uri.getQueryParameter(KugouAlbumIdQuery)?.takeIf(String::isNotBlank),
        )
        MusicSource.Kuwo -> ProviderTrackMetadata.Kuwo(
            mid = id.value.toLongOrNull()
                ?: throw IOException("Invalid Kuwo track ID: ${id.value}"),
        )
        MusicSource.AppleMusic -> ProviderTrackMetadata.AppleMusic(
            catalogId = id.value,
            storefront = uri.getQueryParameter(AppleStorefrontQuery).orEmpty().ifBlank { "us" },
            previewUrl = uri.getQueryParameter(ApplePreviewUrlQuery)?.takeIf(String::isNotBlank),
        )
        MusicSource.Bilibili -> {
            val (bvid, cid) = com.lladlam.melox.core.provider.bilibili.parseBilibiliMediaIdentity(id.value)
                ?: throw IOException("Invalid Bilibili track ID")
            ProviderTrackMetadata.Bilibili(bvid, cid)
        }
        MusicSource.Spotify -> ProviderTrackMetadata.Spotify(
            id.value,
            uri.getQueryParameter(SpotifyIsrcQuery)?.takeIf(String::isNotBlank),
        )
        MusicSource.YouTubeMusic -> ProviderTrackMetadata.Empty
        MusicSource.Qishui -> ProviderTrackMetadata.Empty
        MusicSource.Jellyfin -> ProviderTrackMetadata.Empty
        MusicSource.Local -> ProviderTrackMetadata.Local(
            contentUri = uri.getQueryParameter("localContentUri").orEmpty(),
            fileKey = id.value,
        )
    }

    fun uriForTrack(
        track: MusicTrack,
        quality: AudioQualityTier,
    ): Uri = Uri.Builder()
        .scheme(MeloXScheme)
        .authority(ProviderTrackHost)
        .appendPath(track.id.sourceId.value)
        .appendPath(track.id.value)
        .appendQueryParameter(QualityQuery, quality.name)
        .appendQueryParameter(TrackTitleQuery, track.title)
        .appendQueryParameter(TrackArtistsQuery, track.artists.joinToString("\u001f") { it.name })
        .apply { track.durationMs?.let { appendQueryParameter(TrackDurationQuery, it.toString()) } }
        .apply { if (track.id.sourceId.builtIn == null) appendQueryParameter("standardTrack",
            com.lladlam.melox.core.music.model.MeloXTrackJson.encode(track).toString()) }
        .apply {
            when (val metadata = track.providerMetadata) {
                is ProviderTrackMetadata.QQMusic -> {
                    metadata.mediaMid?.takeIf(String::isNotBlank)?.let {
                        appendQueryParameter(QQMediaMidQuery, it)
                    }
                    metadata.numericSongId?.let {
                        appendQueryParameter(QQNumericIdQuery, it.toString())
                    }
                }
                is ProviderTrackMetadata.Kugou -> {
                    metadata.albumAudioId?.let {
                        appendQueryParameter(KugouAlbumAudioIdQuery, it.toString())
                    }
                    metadata.albumId?.takeIf(String::isNotBlank)?.let {
                        appendQueryParameter(KugouAlbumIdQuery, it)
                    }
                }
                is ProviderTrackMetadata.AppleMusic -> {
                    appendQueryParameter(AppleStorefrontQuery, metadata.storefront)
                    metadata.previewUrl?.takeIf(String::isNotBlank)?.let {
                        appendQueryParameter(ApplePreviewUrlQuery, it)
                    }
                }
                is ProviderTrackMetadata.Bilibili -> Unit
                is ProviderTrackMetadata.Spotify -> {
                    appendQueryParameter(SpotifyTitleQuery, track.title)
                    appendQueryParameter(
                        SpotifyArtistsQuery,
                        track.artists.joinToString("\u001f") { it.name },
                    )
                    track.durationMs?.let { appendQueryParameter(SpotifyDurationQuery, it.toString()) }
                    metadata.isrc?.takeIf(String::isNotBlank)?.let {
                        appendQueryParameter(SpotifyIsrcQuery, it)
                    }
                }
                is ProviderTrackMetadata.Local -> {
                    appendQueryParameter("localContentUri", metadata.contentUri)
                }
                else -> Unit
            }
        }
        .build()
}
