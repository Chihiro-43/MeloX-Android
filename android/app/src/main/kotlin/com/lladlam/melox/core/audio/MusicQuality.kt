package com.lladlam.melox.core.audio

import android.content.Context
import com.lladlam.melox.core.music.model.AudioQualityTier
import java.util.concurrent.ConcurrentHashMap

/** Android mirror of MeloX/Core/Settings/Playback/MusicQuality.swift. */
enum class MusicQuality(
    val apiLevel: String,
    val title: String,
) {
    Standard("standard", "标准"),
    High("exhigh", "高品质"),
    Lossless("lossless", "无损"),
    HiResolution("hires", "Hi-Res"),
    HighDefinitionSurround("jyeffect", "高清环绕声"),
    ImmersiveSurround("sky", "沉浸环绕声"),
    UltraClearMaster("jymaster", "超清母带"),
    Dolby("dolby", "杜比全景声");

    val requiresImmersiveType: Boolean
        get() = this == ImmersiveSurround

    val playbackFallbacks: List<MusicQuality>
        get() = when (this) {
            Standard -> listOf(Standard)
            High -> listOf(High, Standard)
            Lossless -> listOf(Lossless, High, Standard)
            HiResolution -> listOf(HiResolution, Lossless, High, Standard)
            HighDefinitionSurround -> listOf(HighDefinitionSurround, HiResolution, Lossless, High, Standard)
            ImmersiveSurround -> listOf(
                ImmersiveSurround,
                HighDefinitionSurround,
                HiResolution,
                Lossless,
                High,
                Standard,
            )
            // Dolby and UltraClearMaster share the top tier: each falls back to the other first.
            UltraClearMaster -> listOf(
                UltraClearMaster,
                Dolby,
                ImmersiveSurround,
                HighDefinitionSurround,
                HiResolution,
                Lossless,
                High,
                Standard,
            )
            Dolby -> listOf(
                Dolby,
                UltraClearMaster,
                ImmersiveSurround,
                HighDefinitionSurround,
                HiResolution,
                Lossless,
                High,
                Standard,
            )
        }

    fun playbackCandidates(availability: SongAudioAvailability): List<MusicQuality> =
        playbackFallbacks.filter { availability.supports(it.apiLevel) != false }

    companion object {
        fun fromApiLevel(level: String?): MusicQuality? =
            entries.firstOrNull { it.apiLevel == level }
    }
}

data class SongAudioResource(
    val bitrate: Int?,
    val sampleRate: Int?,
    val size: Long?,
)

data class SongAudioAvailability(
    val standard: SongAudioResource? = null,
    val medium: SongAudioResource? = null,
    val high: SongAudioResource? = null,
    val lossless: SongAudioResource? = null,
    val hiResolution: SongAudioResource? = null,
    val highDefinitionSurround: SongAudioResource? = null,
    val immersiveSurround: SongAudioResource? = null,
    val ultraClearMaster: SongAudioResource? = null,
    val dolby: SongAudioResource? = null,
    /** Privilege flags: hires=4096, dolby=16384, jymaster=65536, surround=131072, immersive=262144 */
    val privilegeFlags: Int = 0,
    val isKnown: Boolean = false,
    val maxQuality: MusicQuality? = null,
) {
    fun supports(apiLevel: String): Boolean? {
        if (!isKnown) return null
        val quality = MusicQuality.fromApiLevel(apiLevel) ?: return false
        if (quality == maxQuality) return true
        val conventionalFallbacks = maxQuality?.playbackFallbacks.orEmpty()
        return when (quality) {
            MusicQuality.Standard -> standard != null || high != null || lossless != null || quality in conventionalFallbacks
            MusicQuality.High -> high != null || quality in conventionalFallbacks
            MusicQuality.Lossless -> lossless != null || quality in conventionalFallbacks
            MusicQuality.HiResolution -> hiResolution.hasValidFields() || privilegeFlags and 0x1000 != 0
            MusicQuality.HighDefinitionSurround -> highDefinitionSurround.hasValidFields() || privilegeFlags and 0x20000 != 0
            MusicQuality.ImmersiveSurround -> immersiveSurround.hasValidFields() || privilegeFlags and 0x40000 != 0
            MusicQuality.UltraClearMaster -> ultraClearMaster.hasValidFields() || privilegeFlags and 0x10000 != 0
            // Song detail can omit Dolby metadata. Let the playback endpoint negotiate it.
            MusicQuality.Dolby -> true.takeIf { dolby.hasValidFields() || privilegeFlags and 0x4000 != 0 }
        }
    }

    companion object {
        val Unknown = SongAudioAvailability()
    }
}

private fun SongAudioResource?.hasValidFields(): Boolean =
    this != null && (bitrate != null || sampleRate != null || size != null)

object MusicQualityPreferences {
    private const val PREFERENCES_NAME = "melox_playback"
    private const val KEY_QUALITY = "music_quality"

    fun read(context: Context): MusicQuality {
        val raw = context.applicationContext
            .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .getString(KEY_QUALITY, null)
        return MusicQuality.fromApiLevel(raw) ?: MusicQuality.Standard
    }

    fun write(context: Context, quality: MusicQuality) {
        context.applicationContext
            .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_QUALITY, quality.apiLevel)
            .apply()
        MusicQualityRuntime.selected = quality
    }
}

/**
 * Small process-local bridge between the Media3 resolver and Compose UI.
 * The resolver records the server-returned `level`, so the chip can display
 * the actual quality after MeloX-style fallback instead of the requested label.
 */
object MusicQualityRuntime {
    private data class QualityRecord(
        val requested: MusicQuality,
        val actual: MusicQuality?,
        val bitrate: Int?,
        val format: String?,
    )

    @Volatile
    var selected: MusicQuality = MusicQuality.Standard

    private val actualBySong = ConcurrentHashMap<Long, QualityRecord>()

    fun recordActual(
        songId: Long,
        requested: MusicQuality,
        actual: MusicQuality?,
        bitrate: Int? = null,
        format: String? = null,
    ) {
        // Background analysis can resolve the same song at Standard while the
        // foreground decoder keeps playing Hi-Res. Never let that secondary
        // request replace the quality reported for the user's active selection.
        if (requested == selected) {
            actualBySong[songId] = QualityRecord(requested, actual, bitrate, format)
        }
    }

    fun actualFor(songId: Long?): MusicQuality? =
        songId
            ?.let(actualBySong::get)
            ?.takeIf { it.requested == selected }
            ?.actual

    fun actualIsUnknown(songId: Long?): Boolean =
        songId?.let(actualBySong::get)?.let { it.requested == selected && it.actual == null } == true

    fun bitrateFor(songId: Long?): Int? = songId?.let(actualBySong::get)
        ?.takeIf { it.requested == selected }?.bitrate

    fun formatFor(songId: Long?): String? = songId?.let(actualBySong::get)
        ?.takeIf { it.requested == selected }?.format

    fun clear(songId: Long? = null) {
        if (songId == null) actualBySong.clear() else actualBySong.remove(songId)
    }
}

/**
 * 播放器三处（浮层、核心控件、iOS 风格 V2）共用的音质显示规则：
 * 已下载音质 → 网易云实际协商音质 → 提供方（LX 等）实际音质 → 用户选择。
 */
fun resolveDisplayedQuality(
    downloaded: MusicQuality?,
    actualFor: MusicQuality?,
    providerActual: AudioQualityTier?,
    selected: MusicQuality,
    actualUnknown: Boolean = false,
    downloadedSource: Boolean = downloaded != null,
): MusicQuality? = when {
    downloadedSource -> downloaded
    actualUnknown -> null
    else -> actualFor ?: providerActual?.toDisplayedMusicQuality() ?: selected
}

private fun AudioQualityTier.toDisplayedMusicQuality(): MusicQuality = when (this) {
    AudioQualityTier.Standard -> MusicQuality.Standard
    AudioQualityTier.High -> MusicQuality.High
    AudioQualityTier.Lossless -> MusicQuality.Lossless
    AudioQualityTier.HiResolution -> MusicQuality.HiResolution
    AudioQualityTier.Immersive -> MusicQuality.ImmersiveSurround
    AudioQualityTier.Master -> MusicQuality.UltraClearMaster
}
