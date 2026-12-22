package com.lladlam.melox.core.provider.spotify

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.AccountSummary
import com.lladlam.melox.core.music.provider.SourceAccountLifecycle
import com.lladlam.melox.core.music.provider.LegacyProviderRegistration

/** Legacy construction and playback cache identity for this source. */
internal val spotifyCompatibility = LegacyProviderRegistration(
    source = MusicSource.Spotify,
    construct = {
        SpotifyProvider(context, SpotifyClientConfig.effective(context), httpClient, playbackProviders = { alternatives(MusicSource.Spotify) })
    },
    playbackScope = { context ->
        SpotifySessionStore.read(context).let { session ->
            listOf(session.accountId, session.expiresAtEpochMs).joinToString("|")
        }
    },
    account = { context -> SourceAccountLifecycle(MusicSource.Spotify,
        read = { SpotifySessionStore.read(context).let { AccountSummary(it.isLoggedIn, it.accountId.takeIf(String::isNotBlank)) } },
        clear = { SpotifySessionStore.clear(context) }) },
)
