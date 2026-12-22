package com.lladlam.melox.core.provider.kugou

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.model.ProviderTrackMetadata
import com.lladlam.melox.core.music.provider.LegacySongActionPolicy

internal val kugouSongActionPolicy = LegacySongActionPolicy(
    source = MusicSource.Kugou,
    fallbackMetadata = { ProviderTrackMetadata.Kugou(hash = it) },
)
