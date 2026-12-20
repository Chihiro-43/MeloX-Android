package com.lladlam.melox.core.provider.kuwo

import android.content.Context
import com.lladlam.melox.core.music.provider.LinkedPluginLibrary
import com.lladlam.melox.core.audio.MediaStreamDurationProbe
import com.lladlam.melox.core.lyrics.LyricsDocument
import com.lladlam.melox.core.music.model.AudioQualityTier
import com.lladlam.melox.core.music.model.MusicPage
import com.lladlam.melox.core.music.model.MusicAccountSummary
import com.lladlam.melox.core.music.model.MusicPlaylistDetail
import com.lladlam.melox.core.music.model.MusicPlaylistSummary
import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.model.MusicTrack
import com.lladlam.melox.core.music.model.PlaybackResolution
import com.lladlam.melox.core.music.provider.AccountProfileCapability
import com.lladlam.melox.core.music.provider.ProviderAccountProfile
import com.lladlam.melox.core.music.provider.LyricsCapability
import com.lladlam.melox.core.music.provider.MusicCapability
import com.lladlam.melox.core.music.provider.MusicProvider
import com.lladlam.melox.core.music.provider.PlaybackCapability
import com.lladlam.melox.core.music.provider.PlaylistCapability
import com.lladlam.melox.core.music.provider.SearchCapability
import com.lladlam.melox.core.music.provider.UserLibraryCapability
import com.lladlam.melox.core.music.model.MusicResourceId
import com.lladlam.melox.core.music.model.ProviderTrackMetadata
import com.lladlam.melox.core.music.model.TrackAvailability
import com.lladlam.melox.core.music.provider.MeloXMusicProviders
import com.lladlam.melox.core.plugin.PluginMusicProvider
import com.lladlam.melox.playback.LegacyPluginPlayback
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient

class KuwoProvider(
    context: Context,
    private val sessionProvider: () -> KuwoSession = { KuwoSession("", "", "") },
    httpClient: OkHttpClient = com.lladlam.melox.core.network.MeloXHttpClient.shared,
) : MusicProvider,
    SearchCapability,
    PlaybackCapability,
    LyricsCapability,
    UserLibraryCapability,
    AccountProfileCapability,
    PlaylistCapability {
    override val source: MusicSource = MusicSource.Kuwo
    override val displayName: String = source.displayName
    override val capabilities: Set<MusicCapability> = setOf(
        MusicCapability.Search,
        MusicCapability.Playback,
        MusicCapability.Lyrics,
        MusicCapability.Library,
        MusicCapability.Playlists,
    )

    private val appContext = context.applicationContext
    private val api = KuwoApiClient(httpClient, appContext, MediaStreamDurationProbe(context, httpClient).let { probe -> { url, headers -> probe.durationMs(url, headers) } })
    private val playlists = KuwoPlaylistClient(sessionProvider, httpClient)
    private val lyricsClient = KuwoLyricsClient(httpClient)

    override suspend fun searchSongs(
        query: String,
        page: Int,
        pageSize: Int,
    ): MusicPage<MusicTrack> {
        legacySearch.initialize(appContext)
        if (legacySearch.enabled.value) {
            val registry = MeloXMusicProviders.create(appContext)
            val plugin = registry[legacySearch.source] as? PluginMusicProvider
            if (plugin != null && legacySearch.approved(plugin.archiveDigest) && plugin.supports(MusicCapability.Search)) {
                try {
                    val result = plugin.searchSongs(query.trim(), page.coerceAtLeast(1), pageSize.coerceIn(1, 50))
                    val tracks = result.items.map { track ->
                        fun legacyId(id: MusicResourceId): MusicResourceId {
                            require(id.sourceId == legacySearch.source && legacySearch.accepts(id.value))
                            return MusicResourceId(source, id.value)
                        }
                        val id = legacyId(track.id)
                        track.copy(
                            id = id,
                            artists = track.artists.map { it.copy(id = it.id?.let(::legacyId)) },
                            album = track.album?.let { it.copy(id = it.id?.let(::legacyId), artworkUrl = track.artworkUrl) },
                            availability = TrackAvailability.Playable,
                            providerMetadata = ProviderTrackMetadata.Kuwo(requireNotNull(id.value.toLongOrNull())),
                        )
                    }
                    if (registry[legacySearch.source] === plugin && legacySearch.approved(plugin.archiveDigest)) {
                        return result.copy(items = tracks)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Reads can fall back to the built-in provider.
                }
            }
        }
        return api.searchSongs(query, page, pageSize)
    }

    override suspend fun resolvePlayback(
        track: MusicTrack,
        quality: AudioQualityTier,
    ): PlaybackResolution = api.resolvePlayback(track, quality)

    override suspend fun lyrics(track: MusicTrack): LyricsDocument = lyricsClient.lyrics(track)

    override suspend fun accountProfile(): ProviderAccountProfile? {
        val session = sessionProvider()
        if (!session.isLoggedIn) return null
        return ProviderAccountProfile(
            id = session.userId,
            nickname = session.nickname.ifBlank { "酷我用户" },
        )
    }

    override suspend fun accountSummary(): MusicAccountSummary? = sessionProvider().takeIf(KuwoSession::isLoggedIn)?.let {
        MusicAccountSummary(source, it.userId, it.nickname.ifBlank { "酷我用户" }, subtitle = "手机号登录")
    }

    override suspend fun userPlaylists(page: Int, pageSize: Int): MusicPage<MusicPlaylistSummary> =
        LinkedPluginLibrary.playlists(appContext, source, page, pageSize) {
            sessionProvider().takeIf { it.isLoggedIn }?.userId
        } ?: playlists.userPlaylists(page, pageSize)

    override suspend fun playlistDetail(
        playlist: MusicPlaylistSummary,
        page: Int,
        pageSize: Int,
    ): MusicPlaylistDetail = LinkedPluginLibrary.kuwoDetail(appContext, playlist, page, pageSize) {
        sessionProvider().takeIf { it.isLoggedIn }?.userId
    } ?: playlists.detail(playlist, page, pageSize)

    internal companion object {
        val legacySearch = LegacyPluginPlayback.Binding(
            MusicSource.Kuwo, "org.melox.kuwo", Regex("[1-9][0-9]{0,18}"),
            setOf("b8f7c78b0201e88a9e2b85931286afe789e907bedb504862907d348067e44141") + com.lladlam.melox.core.music.provider.ReviewedMigrationPackages.approved(MusicSource.Kuwo), preferenceSuffix = "legacy_search",
        )
    }
}
