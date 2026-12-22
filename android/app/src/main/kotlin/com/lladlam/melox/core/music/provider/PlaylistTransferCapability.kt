package com.lladlam.melox.core.music.provider

import com.lladlam.melox.core.music.model.MusicPlaylistSummary
import com.lladlam.melox.core.music.model.MusicTrack

/** Optional account-bound transfer semantics for compatibility providers. Ordinary plugins use
 * their already declared playlist/read/write capabilities; this does not grant any new methods. */
interface PlaylistTransferCapability {
    fun transferSignedIn(): Boolean
    fun bindTransfer(): PlaylistTransfer
}

interface PlaylistTransfer {
    fun current(): Boolean
    suspend fun playlists(): List<MusicPlaylistSummary>
    suspend fun tracks(playlist: MusicPlaylistSummary): List<MusicTrack>
    suspend fun createDestination(title: String): MusicPlaylistSummary
    suspend fun append(track: MusicTrack, destination: MusicPlaylistSummary)
}
