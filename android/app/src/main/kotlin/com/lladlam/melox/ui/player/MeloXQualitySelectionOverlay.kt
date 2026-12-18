package com.lladlam.melox.ui.player

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.lladlam.melox.R
import com.lladlam.melox.core.audio.MusicQuality
import com.lladlam.melox.core.audio.MusicQualityPreferences
import com.lladlam.melox.core.audio.MusicQualityRuntime
import com.lladlam.melox.core.audio.resolveDisplayedQuality
import com.lladlam.melox.core.audio.NeteaseQualityClient
import com.lladlam.melox.core.audio.SongAudioResource
import com.lladlam.melox.core.audio.SongAudioAvailability
import com.lladlam.melox.core.download.MeloXDownloadStore
import com.lladlam.melox.core.music.model.AudioQualityTier
import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.model.SourceId
import com.lladlam.melox.playback.PlaybackTrackIdentity
import com.lladlam.melox.playback.CrossProviderPlaybackRuntime
import com.lladlam.melox.playback.ProviderPlaybackQualityRuntime
import com.lladlam.melox.core.music.provider.PlaybackAccountStore
import com.lladlam.melox.ui.glass.MeloXAlertDialog
import io.github.neoruaa.glasmio.ui.GlasmioButton
import com.lladlam.melox.ui.meloXHaptic
import com.lladlam.melox.ui.meloXSelectionHaptic
import kotlinx.coroutines.delay

/** Reports the active audio quality; changing the preference belongs to Settings. */
@Composable
internal fun MeloXQualitySelectionOverlay(
    state: MeloXPlaybackUiState,
    visible: Boolean,
    onDismiss: () -> Unit,
    onOpenPlaybackSettings: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val downloads = remember(context) { MeloXDownloadStore.get(context) }
    val client = remember(context) {
        NeteaseQualityClient(
            cookieProvider = { PlaybackAccountStore.neteaseCookie(context) },
        )
    }
    val identity = remember(state.mediaId) { state.mediaId?.let(PlaybackTrackIdentity::decode) }
    val sourceId = identity?.sourceId ?: SourceId.fromBuiltIn(MusicSource.Netease)
    val source = sourceId.builtIn
    val songId = identity
        ?.takeIf { it.sourceId.builtIn == MusicSource.Netease }
        ?.value
        ?.toLongOrNull()
    val downloaded = songId?.let(downloads::recordFor)
    val downloadedQuality = downloaded?.quality
    var availability by remember(state.mediaId, visible) {
        mutableStateOf(SongAudioAvailability.Unknown)
    }
    var providerActual by remember(state.mediaId, visible) {
        mutableStateOf(ProviderPlaybackQualityRuntime.actualFor(identity))
    }
    var playbackBitrate by remember(state.mediaId, visible) {
        mutableStateOf(songId?.let(MusicQualityRuntime::bitrateFor))
    }
    var actualUnknown by remember(state.mediaId, visible) {
        mutableStateOf(MusicQualityRuntime.actualIsUnknown(songId))
    }
    var fallbackSource by remember(state.mediaId, visible) {
        mutableStateOf(CrossProviderPlaybackRuntime.sourceFor(songId))
    }

    // The provider/LX fallback records its negotiated tier asynchronously after
    // Media3 asks for the source. Poll for every source, not only non-NetEase:
    // a NetEase track may itself fall back to LX/CHKSZ.
    LaunchedEffect(visible, identity) {
        if (!visible) return@LaunchedEffect
        while (visible) {
            providerActual = ProviderPlaybackQualityRuntime.actualFor(identity)
            playbackBitrate = songId?.let(MusicQualityRuntime::bitrateFor)
            actualUnknown = MusicQualityRuntime.actualIsUnknown(songId)
            delay(180L)
        }
    }
    LaunchedEffect(visible, source, songId, downloaded != null) {
        if (!visible) return@LaunchedEffect
        if (source != MusicSource.Netease) {
            availability = SongAudioAvailability.Unknown
            return@LaunchedEffect
        }
        fallbackSource = CrossProviderPlaybackRuntime.sourceFor(songId)
        if (songId == null) return@LaunchedEffect
        if (downloaded != null) {
            availability = SongAudioAvailability.Unknown
            return@LaunchedEffect
        }
        availability = runCatching { client.audioAvailability(songId) }
            .getOrDefault(SongAudioAvailability.Unknown)
    }
    LaunchedEffect(visible, songId) {
        if (!visible || songId == null) return@LaunchedEffect
        while (visible) {
            fallbackSource = CrossProviderPlaybackRuntime.sourceFor(songId)
            delay(180L)
        }
    }

    val selected = downloadedQuality ?: MusicQualityPreferences.read(context)
    val actualQuality = resolveDisplayedQuality(
        downloaded = downloadedQuality,
        actualFor = MusicQualityRuntime.actualFor(songId),
        providerActual = providerActual,
        selected = selected,
        actualUnknown = actualUnknown,
        downloadedSource = downloaded != null,
    )
    val sourceLabel = when {
        downloaded != null -> stringResource(R.string.player_quality_downloaded)
        fallbackSource != null -> stringResource(R.string.player_quality_actual_source, fallbackSource!!.displayName)
        source != MusicSource.Netease -> stringResource(R.string.player_quality_source, sourceId.displayName)
        else -> stringResource(R.string.player_quality_current_playback)
    }
    val details = actualQuality?.let { quality ->
        qualityDetails(
            context = context,
            resource = availability.resourceFor(quality)?.let { metadata ->
                val actualBitrate = if (source == MusicSource.Netease) playbackBitrate else null
                if (actualBitrate != null) metadata.copy(bitrate = actualBitrate) else metadata
            } ?: playbackBitrate?.let { bitrate ->
                SongAudioResource(bitrate, null, null)
            },
            quality = quality,
            source = sourceId,
            downloaded = downloaded != null,
        )
    }

    val haptic = meloXHaptic()
    MeloXAlertDialog(
        visible = visible,
        onDismiss = onDismiss,
        title = stringResource(R.string.player_quality_title),
        buttons = emptyList(),
    ) { close ->
        val foreground = LocalContentColor.current
        Column(Modifier.padding(horizontal = 8.dp).padding(bottom = 16.dp)) {
            Text(
                text = stringResource(
                    R.string.player_quality_current,
                    actualQuality?.title ?: stringResource(R.string.player_quality_unknown),
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = foreground,
            )
            if (details != null) {
                Text(
                    text = details,
                    modifier = Modifier.padding(top = 4.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = foreground.copy(alpha = 0.8f),
                )
            }
            Text(
                text = sourceLabel,
                modifier = Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = foreground.copy(alpha = 0.7f),
            )
        }
        androidx.compose.foundation.layout.Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
        ) {
            GlasmioButton(
                onClick = {
                    meloXSelectionHaptic(haptic)
                    // 先同步关掉浮层状态，再跳转设置。走 close{} 会等退场动画结束才跳转，
                    // 期间宿主仍视为「音质浮层可见」，回到播放器时浮层会被重新弹出。
                    onDismiss()
                    onOpenPlaybackSettings()
                },
                modifier = Modifier.weight(1f),
                emphasis = io.github.neoruaa.glasmio.glass.GlassEmphasis.Regular,
                content = { Text(stringResource(R.string.player_quality_settings)) },
            )
            GlasmioButton(
                onClick = {
                    meloXSelectionHaptic(haptic)
                    close(onDismiss)
                },
                modifier = Modifier.weight(1f),
                emphasis = io.github.neoruaa.glasmio.glass.GlassEmphasis.Prominent,
                content = { Text(stringResource(R.string.player_quality_confirm)) },
            )
        }
    }
}

private fun SongAudioAvailability.resourceFor(quality: MusicQuality): SongAudioResource? = when (quality) {
    MusicQuality.Standard -> standard
    MusicQuality.High -> high ?: medium
    MusicQuality.Lossless -> lossless
    MusicQuality.HiResolution -> hiResolution
    MusicQuality.HighDefinitionSurround -> highDefinitionSurround
    MusicQuality.ImmersiveSurround -> immersiveSurround
    MusicQuality.UltraClearMaster -> ultraClearMaster
    MusicQuality.Dolby -> dolby
}

private fun qualityDetails(
    context: android.content.Context,
    resource: SongAudioResource?,
    quality: MusicQuality,
    source: SourceId,
    downloaded: Boolean,
): String {
    if (downloaded) return context.getString(R.string.player_quality_local_file)
    val details = buildList {
        resource?.bitrate?.let { add("${it / 1000} kbps") }

        resource?.sampleRate?.let { add("${it / 1_000.0} kHz") }
        when (quality) {
            MusicQuality.HighDefinitionSurround,
            MusicQuality.ImmersiveSurround,
            -> add(context.getString(R.string.player_quality_channels_51))
            MusicQuality.Dolby -> add(context.getString(R.string.player_quality_channels_51))
            else -> if (source.builtIn == MusicSource.Netease) add(context.getString(R.string.player_quality_channels_2))
        }
    }
    return details.joinToString(" · ").ifBlank {
        context.getString(R.string.player_quality_no_params, source.displayName)
    }
}

