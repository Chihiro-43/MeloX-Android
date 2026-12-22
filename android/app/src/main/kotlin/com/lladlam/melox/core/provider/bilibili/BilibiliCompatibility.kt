package com.lladlam.melox.core.provider.bilibili

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.LegacyProviderRegistration

/** Legacy construction and playback cache identity for this source. */
internal val bilibiliCompatibility = LegacyProviderRegistration(
    source = MusicSource.Bilibili,
    construct = {
        BilibiliProvider(
            sessionProvider = { BilibiliSessionStore.read(context) },
            httpClient = httpClient,
            associationProvider = { bvid, cid -> BilibiliPlaybackAssociationStore.read(context, bvid, cid) },
            apiCache = BilibiliApiCache.shared(context),
            sessionRevisionProvider = { BilibiliSessionStore.revision(context) },
            directedTrafficProvider = { BilibiliDirectedTrafficPolicy.isActive(context) },
            context = context,
        )
    },
    playbackScope = { context ->
        listOf(
            BilibiliSessionStore.read(context).cookie,
            BilibiliPlaybackAssociationStore.revision(context),
            "directedTraffic=${BilibiliDirectedTrafficPolicy.isActive(context)}",
        ).joinToString("|")
    },
)
