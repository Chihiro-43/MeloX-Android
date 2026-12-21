package com.lladlam.melox.core.music.provider

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.model.MusicTrack
import com.lladlam.melox.core.music.model.ProviderTrackMetadata
import com.lladlam.melox.core.music.model.TrackAvailability
import kotlin.math.abs

internal data class PlaybackMatchScore(
    val candidate: MusicTrack,
    val score: Int,
)

/** Strict recording match used by host playback before trying another source. */
internal object PlaybackTrackMatcher {
    private const val DurationToleranceMs = 3_000L
    private const val MinimumScore = 110

    fun rank(
        source: MusicTrack,
        candidates: List<MusicTrack>,
        excludedSource: MusicSource,
    ): List<PlaybackMatchScore> = candidates
        .asSequence()
        .mapNotNull { candidate -> score(source, candidate, excludedSource) }
        .filter { it.score >= MinimumScore }
        .sortedByDescending(PlaybackMatchScore::score)
        .toList()

    fun score(
        source: MusicTrack,
        candidate: MusicTrack,
        excludedSource: MusicSource,
    ): PlaybackMatchScore? {
        if (candidate.id.sourceId.builtIn == excludedSource) return null
        if (TrackAggregation.normalize(source.title) != TrackAggregation.normalize(candidate.title)) return null
        val sourceArtists = source.artists.map { TrackAggregation.normalizeArtist(it.name) }.filter(String::isNotBlank).toSet()
        val candidateArtists = candidate.artists.map { TrackAggregation.normalizeArtist(it.name) }.filter(String::isNotBlank).toSet()
        if (sourceArtists.isEmpty() || candidateArtists.isEmpty() || sourceArtists.intersect(candidateArtists).isEmpty()) return null
        val sourcePrimaryArtist = source.artists.firstOrNull()?.name?.let(TrackAggregation::normalizeArtist)
        val candidatePrimaryArtist = candidate.artists.firstOrNull()?.name?.let(TrackAggregation::normalizeArtist)
        if (sourcePrimaryArtist.isNullOrBlank() || sourcePrimaryArtist != candidatePrimaryArtist) return null
        val sourceIsrc = (source.providerMetadata as? ProviderTrackMetadata.Spotify)
            ?.isrc?.uppercase()
        val candidateIsrc = (candidate.providerMetadata as? ProviderTrackMetadata.Spotify)
            ?.isrc?.uppercase()
        if (sourceIsrc != null && candidateIsrc != null && sourceIsrc != candidateIsrc) return null
        val durationDelta = if (source.durationMs != null && candidate.durationMs != null) {
            abs(source.durationMs - candidate.durationMs)
        } else null
        if (durationDelta != null && durationDelta > DurationToleranceMs) return null
        if (source.durationMs != null && candidate.durationMs == null) return null
        val availability = when (candidate.availability) {
            TrackAvailability.Playable -> 30
            TrackAvailability.Unknown -> 10
            else -> return null
        }
        val artistScore = if (sourceArtists == candidateArtists) 30 else 20
        val durationScore = when {
            durationDelta != null -> (30 - durationDelta / 100L).coerceAtLeast(0L).toInt()
            // 两边都没有时长时，完整歌手名单顶替时长分。否则 110 的门槛会把唯一合格的结果丢掉。
            source.durationMs == null && sourceArtists == candidateArtists -> 30
            else -> 0
        }
        return PlaybackMatchScore(candidate, 40 + artistScore + durationScore + availability + sourcePriority(candidate.id.sourceId.builtIn))
    }

    private fun sourcePriority(source: MusicSource?): Int = when (source) {
        MusicSource.QQMusic -> 5
        MusicSource.AppleMusic -> 4
        MusicSource.Netease -> 3
        MusicSource.Kugou -> 2
        MusicSource.KugouLite -> 2
        MusicSource.Kuwo -> 2
        MusicSource.Bilibili -> 1
        MusicSource.Spotify -> 0
        MusicSource.YouTubeMusic -> 0
        MusicSource.Jellyfin -> 0
        MusicSource.Local -> 0
        MusicSource.Qishui -> 0
        null -> 0
    }
}
