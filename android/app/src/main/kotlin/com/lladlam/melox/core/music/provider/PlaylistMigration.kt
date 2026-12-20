package com.lladlam.melox.core.music.provider

import android.content.Context
import com.lladlam.melox.core.account.NeteaseSessionStore
import com.lladlam.melox.core.library.NeteaseLibraryClient
import com.lladlam.melox.core.library.NeteasePlaylistSummary
import com.lladlam.melox.core.music.model.MusicPlaylistSummary
import com.lladlam.melox.core.music.model.MusicResourceId
import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.model.MusicTrack
import com.lladlam.melox.core.music.model.MusicArtistRef
import com.lladlam.melox.core.music.model.SourceId
import com.lladlam.melox.core.music.model.TrackAvailability
import com.lladlam.melox.core.network.NeteaseMusicOperationsClient
import com.lladlam.melox.core.network.NeteaseSearchClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs

internal class PlaylistMigration(context: Context, private val registry: MusicProviderRegistry) {
    private val app = context.applicationContext
    private val accounts = ProviderAccountManager(app)
    private val cookie = { NeteaseSessionStore.readCookie(app) }
    private val neteaseLibrary = NeteaseLibraryClient(cookie, context = app)
    private val neteaseOperations = NeteaseMusicOperationsClient(cookieProvider = cookie, context = app)

    data class Source(val id: SourceId, val name: String, val signedIn: Boolean)
    data class Result(
        val playlist: String,
        val target: String,
        val copied: Int,
        val unmatched: Int,
        val failed: Boolean,
    )

    fun sources(): List<Source> = providers().filter { provider ->
        provider.sourceId.builtIn == MusicSource.Netease ||
            (provider is PlaylistCapability && provider.supports(MusicCapability.Playlists) &&
                (provider is UserLibraryCapability && provider.supports(MusicCapability.Library) ||
                    provider.sourceId.builtIn == MusicSource.Local))
    }.map(::source)

    fun targets(sourceId: SourceId?): List<Source> = providers().filter { provider ->
        provider.sourceId != sourceId && provider is SearchCapability &&
            provider.supports(MusicCapability.Search) &&
            (provider.sourceId.builtIn == MusicSource.Netease ||
                (provider is PlaylistCreateCapability && provider is PlaylistWriteCapability &&
                    (provider.sourceId.builtIn != null ||
                        provider.supports(MusicCapability.PlaylistCreate) && provider.supports(MusicCapability.PlaylistWrite))))
    }.map(::source)

    private fun providers() = registry.providers + registry.enabledDynamicProviders()

    private fun source(provider: MusicProvider) = Source(
        provider.sourceId, provider.displayName,
        when (val builtIn = provider.sourceId.builtIn) {
            MusicSource.Netease -> NeteaseSessionStore.containsMusicU(cookie())
            null -> true
            else -> accounts.state(builtIn).loggedIn
        },
    )

    suspend fun playlists(source: SourceId): List<MusicPlaylistSummary> = withContext(Dispatchers.IO) {
        if (source.builtIn == MusicSource.Netease) {
            val profile = NeteaseSearchClient(cookieProvider = cookie).accountProfile()
            return@withContext neteaseLibrary.userPlaylistsBlocking(profile.userId).map { it.toSummary() }
        }
        val provider = registry.require(source)
        val playlists = linkedMapOf<MusicResourceId, MusicPlaylistSummary>()
        var page = 1
        do {
            val result = if (provider is UserLibraryCapability) provider.userPlaylists(page++, PageSize)
                else (provider as PlaylistWriteCapability).writablePlaylists(page++, PageSize)
            val before = playlists.size
            result.items.forEach { playlists[it.id] = it }
            check(!result.hasMore || playlists.size > before) { "Playlist pagination did not advance" }
        } while (result.hasMore)
        playlists.values.toList()
    }

    suspend fun migrate(
        source: SourceId,
        playlists: List<MusicPlaylistSummary>,
        targets: List<Source>,
        onResult: suspend (Result) -> Unit,
    ) = withContext(Dispatchers.IO) {
        require(targets.all { it.id != source })
        val sourceProvider = registry[source]
        val matched = mutableMapOf<Pair<SourceId, MusicResourceId>, MusicTrack?>()
        for (playlist in playlists.distinctBy { it.id }) {
            currentCoroutineContext().ensureActive()
            val tracks = sourceProvider?.let { attempt { tracks(it, playlist) } }
            for (target in targets.distinctBy { it.id }) {
                currentCoroutineContext().ensureActive()
                var copied = 0
                var unmatched = 0
                val completed = tracks != null && attempt {
                    val provider = registry.require(target.id)
                    val search = provider as SearchCapability
                    val destination = if (target.id.builtIn == MusicSource.Netease) {
                        neteaseOperations.createPlaylist(playlist.title, privatePlaylist = true).toSummary()
                    } else {
                        (provider as PlaylistCreateCapability).createPlaylist(playlist.title)
                    }
                    require(destination.id.sourceId == target.id)
                    for (track in tracks) {
                        currentCoroutineContext().ensureActive()
                        check(registry[target.id] === provider)
                        val key = target.id to track.id
                        if (key !in matched) {
                            val query = if (target.id.builtIn == MusicSource.Local) track.title
                                else "${track.title} ${track.artists.firstOrNull()?.name.orEmpty()}".trim()
                            matched[key] = migrationMatch(
                                track, search.searchSongs(query, pageSize = 20).items.filter { it.id.sourceId == target.id },
                            )
                        }
                        val match = matched[key]
                        if (match == null) {
                            unmatched++
                            continue
                        }
                        currentCoroutineContext().ensureActive()
                        check(registry[target.id] === provider)
                        if (target.id.builtIn == MusicSource.Netease) {
                            neteaseOperations.addSongToPlaylist(match.id.value.toLong(), destination.id.value.toLong())
                        } else {
                            (provider as PlaylistWriteCapability).addTrackToPlaylist(match, destination)
                        }
                        copied++
                    }
                    true
                } == true
                onResult(Result(playlist.title, target.name, copied, unmatched, failed = !completed))
            }
        }
    }

    private suspend fun tracks(provider: MusicProvider, playlist: MusicPlaylistSummary): List<MusicTrack> {
        if (provider.sourceId.builtIn == MusicSource.Netease) {
            return neteaseLibrary.playlistDetail(playlist.id.value.toLong()).songs.map { song ->
                MusicTrack(
                    MusicResourceId(MusicSource.Netease, song.id.toString()), song.name,
                    song.artists.split(" / ").filter(String::isNotBlank).map { MusicArtistRef(name = it) },
                    durationMs = song.durationMs.takeIf { it > 0 },
                )
            }
        }
        val reader = provider as PlaylistCapability
        val tracks = mutableListOf<MusicTrack>()
        val seenPages = hashSetOf<List<MusicResourceId>>()
        var page = 1
        do {
            check(registry[provider.sourceId] === provider)
            currentCoroutineContext().ensureActive()
            val result = reader.playlistDetail(playlist, page++, PageSize)
            val more = result.hasMore ?: result.total?.let { tracks.size + result.tracks.size < it }
                ?: (result.tracks.size == PageSize)
            check(!more || (result.tracks.isNotEmpty() && seenPages.add(result.tracks.map { it.id }))) {
                "Playlist track pagination did not advance"
            }
            tracks.addAll(result.tracks)
        } while (more)
        return tracks
    }

    private fun NeteasePlaylistSummary.toSummary() = MusicPlaylistSummary(
        MusicResourceId(MusicSource.Netease, id.toString()), name, coverUrl, creatorName, trackCount = trackCount,
    )

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val PageSize = 50
    }
}

internal fun migrationMatch(track: MusicTrack, candidates: List<MusicTrack>): MusicTrack? {
    val title = TrackAggregation.normalize(track.title)
    val artist = track.artists.firstOrNull()?.name?.let(TrackAggregation::normalizeArtist)
    val duration = track.durationMs?.takeIf { it > 0 }
    val isrc = track.isrc?.takeIf(String::isNotBlank)
    return candidates.asSequence()
        .filter { it.availability == TrackAvailability.Playable || it.availability == TrackAvailability.Unknown }
        .mapNotNull { candidate ->
            val candidateIsrc = candidate.isrc?.takeIf(String::isNotBlank)
            if (isrc != null && candidateIsrc != null) {
                return@mapNotNull if (isrc.equals(candidateIsrc, ignoreCase = true)) candidate to 0L else null
            }
            val candidateArtist = candidate.artists.firstOrNull()?.name?.let(TrackAggregation::normalizeArtist)
            if (title.isBlank() || artist.isNullOrBlank() || TrackAggregation.normalize(candidate.title) != title ||
                candidateArtist != artist) return@mapNotNull null
            val candidateDuration = candidate.durationMs?.takeIf { it > 0 }
            val delta = if (duration != null && candidateDuration != null) abs(duration - candidateDuration) else 3_001L
            if (delta > 3_000L && candidateDuration != null && duration != null) null else candidate to (delta + 1)
        }
        .minByOrNull { it.second }?.first
}
