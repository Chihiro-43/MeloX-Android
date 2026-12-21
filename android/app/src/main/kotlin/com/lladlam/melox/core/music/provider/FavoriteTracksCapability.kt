package com.lladlam.melox.core.music.provider

import com.lladlam.melox.core.music.model.MusicTrack

/** Read the active account's favorite tracks without guessing a playlist by title. */
interface FavoriteTracksCapability {
    suspend fun favoriteTracks(): List<MusicTrack>
}
