package com.lladlam.melox.core.provider.bilibili

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.LegacySongActionPolicy

internal val bilibiliSongActionPolicy = LegacySongActionPolicy(
    source = MusicSource.Bilibili,
    publicLink = { id -> id.substringBefore(':').takeIf(String::isNotBlank)?.let { "https://www.bilibili.com/video/$it" } },
)
