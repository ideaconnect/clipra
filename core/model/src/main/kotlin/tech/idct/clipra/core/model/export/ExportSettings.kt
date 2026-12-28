package tech.idct.clipra.core.model.export

import kotlinx.serialization.Serializable
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Format
import tech.idct.clipra.core.model.FrameRate
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Resolution
import tech.idct.clipra.core.model.Size
import tech.idct.clipra.core.model.Srt
import java.util.Locale
import kotlin.math.roundToInt

/** Video codecs Clipra exports: [factor] scales the H.264 bitrate for the same quality. */
@Serializable
enum class VideoCodec(val mimeType: String, val factor: Double) {
    H264("video/avc", 1.0),
    HEVC("video/hevc", 0.6),
    AV1("video/av01", 0.5),
}

@Serializable
enum class ExportQuality(val factor: Double) {
    Smaller(0.6),
    Recommended(1.0),
    High(1.6),
}

/** What happens to caption clips: drawn into the video, saved as a `.srt` file, or left out. */
@Serializable
enum class CaptionMode { BurnIn, Srt, Off }

/** The files Export can save next to the video (#59, "Also save"), named like it. */
@Serializable
enum class ExportExtra(val extension: String, val mimeType: String) {
    /** The captions as SubRip. */
    Captions("srt", "application/x-subrip"),

    /** The sound alone, as it is in the video. */
    Audio("m4a", "audio/mp4"),

    /** The frame at the playhead. */
    Cover("jpg", "image/jpeg"),

    /** The timeline as OpenTimelineIO JSON, for other editors. */
    Project("otio", "application/octet-stream"),
}

/** The sound files a project that is only sound exports to (#523). */
@Serializable
enum class SoundFormat(val extension: String, val mimeType: String) {
    /** 16-bit stereo PCM. */
    Wav("wav", "audio/x-wav"),

    /**
     * Not written yet (#524): [ExportSettings.withWritableSound] gives [Wav] for it. It is
     * declared already because a project file with a name this version doesn't know can't be
     * read at all, and the files travel between phones and the desktop.
     */
    Mp3("mp3", "audio/mpeg"),
}

/**
 * Export options (Export board, docs/product/spec.md section 16). The output keeps the project's
 * ratio; [resolution] is its short side. A project that is only sound (`Project.isSoundOnly`)
 * exports by [soundFormat] and [soundRate] instead, and leaves the picture's options as they are.
 */
@Serializable
data class ExportSettings(
    val resolution: Resolution = Resolution.FHD,
    val frameRate: FrameRate = FrameRate.Fps30,
    val codec: VideoCodec = VideoCodec.H264,
    val quality: ExportQuality = ExportQuality.Recommended,
    /**
     * A custom video bitrate in Mbps (#333), used in place of [quality]'s, which stays the preset
     * under it. Null for a preset, and then not written. The desktop saves it under the same name.
     * The stored number is kept as it is; [videoMbps] holds it within [CUSTOM_MBPS_MIN] to
     * [CUSTOM_MBPS_MAX].
     */
    val customMbps: Double? = null,
    val captions: CaptionMode = CaptionMode.BurnIn,
    /** What else to save next to the video (#59). */
    val extras: Set<ExportExtra> = emptySet(),
    /** The cover's moment on the timeline: where the playhead was when Export opened. */
    val coverUs: Long = 0,
    /** The file a project that is only sound is exported to (#523). */
    val soundFormat: SoundFormat = SoundFormat.Wav,
    /**
     * That file's sample rate in hertz, one of [SOUND_RATES]. Stored as a number, so that a rate
     * a later version offers doesn't make the project unreadable here.
     */
    val soundRate: Int = DEFAULT_SOUND_RATE,
) {
    fun outputSize(project: Project): Size = project.format.copy(resolution = resolution).outputSize

    /** The project as the video shows it: caption clips only when they are burned in. */
    fun drawn(project: Project): Project = if (captions == CaptionMode.BurnIn) {
        project
    } else {
        project.copy(
            layers = project.layers.map { layer ->
                layer.copy(clips = layer.clips.filter { it.type != ClipType.Caption })
            },
        )
    }

    /**
     * The files this export saves next to the video: the [extras], and the captions also when
     * they are a separate file. Captions only when there are some, sound only when some plays.
     * Next to a sound file (#523) only the project: it has no frame for a cover and shows no
     * captions.
     */
    fun savedExtras(project: Project): Set<ExportExtra> = buildSet {
        addAll(extras)
        if (project.isSoundOnly) {
            retainAll(setOf(ExportExtra.Project))
            return@buildSet
        }
        if (captions == CaptionMode.Srt) add(ExportExtra.Captions)
        if (Srt.cues(project).isEmpty()) remove(ExportExtra.Captions)
        if (!project.hasSound) remove(ExportExtra.Audio)
    }

    /** The video bitrate: the [customMbps] one, held within its range, or the [presetMbps]. */
    val videoMbps: Double get() = customMbps?.let { custom(it) } ?: presetMbps

    /**
     * The bitrate of the [quality] preset: the H.264 base for the resolution at 30 fps (720p 7.5,
     * 1080p 12, 1440p 24, 2160p 45 Mbps), ×1.5 above 30 fps, times the quality and codec factors.
     */
    val presetMbps: Double
        get() {
            val base = when (resolution) {
                Resolution.HD -> 7.5
                Resolution.FHD -> 12.0
                Resolution.QHD -> 24.0
                Resolution.UHD -> 45.0
            }
            val fps = if (frameRate.fps > 30) 1.5 else 1.0
            return base * fps * quality.factor * codec.factor
        }

    val videoBitrate: Int get() = (videoMbps * 1_000_000).roundToInt()

    /** Bitrate × duration / 8 plus about 1.3 MB of audio, in decimal megabytes. */
    fun estimatedMegabytes(durationUs: Long): Double =
        videoMbps * durationUs / 1_000_000.0 / 8 + AUDIO_MB

    /**
     * These settings with a sound file this version can write (#523): WAV until there is an MP3
     * encoder (#524), as an unsupported codec falls back to H.264, at one of [SOUND_RATES].
     */
    fun withWritableSound(): ExportSettings = copy(
        soundFormat = SoundFormat.Wav,
        soundRate = soundRate.takeIf { it in SOUND_RATES } ?: DEFAULT_SOUND_RATE,
    )

    /** The bitrate of the sound file (#523): two channels of 16 bits at [soundRate]. */
    val soundMbps: Double get() = soundRate * SOUND_FRAME_BYTES * 8 / 1_000_000.0

    /** The size of the sound file (#523): sample rate × 4 bytes × duration, in megabytes. */
    fun estimatedSoundMegabytes(durationUs: Long): Double =
        soundMbps * durationUs / 1_000_000.0 / 8

    companion object {
        const val AUDIO_MB = 1.3

        /** The sample rates a sound file takes, in hertz (#523). */
        val SOUND_RATES = listOf(44_100, 48_000)
        const val DEFAULT_SOUND_RATE = 48_000

        /** A 16-bit sample for each of the two channels. */
        private const val SOUND_FRAME_BYTES = 4

        /** The bitrates a custom bitrate takes, in Mbps. */
        const val CUSTOM_MBPS_MIN = 0.5
        const val CUSTOM_MBPS_MAX = 200.0

        /** A custom bitrate within [CUSTOM_MBPS_MIN] to [CUSTOM_MBPS_MAX]; NaN gives the least. */
        fun custom(mbps: Double): Double = if (mbps.isNaN()) {
            CUSTOM_MBPS_MIN
        } else {
            mbps.coerceIn(CUSTOM_MBPS_MIN, CUSTOM_MBPS_MAX)
        }

        /** Starts from the project's own resolution and frame rate. */
        fun forProject(format: Format) =
            ExportSettings(resolution = format.resolution, frameRate = format.frameRate)
    }
}

/**
 * "~64.3": rounded at 100 MB and above, one decimal below, as the design shows it, in the
 * user's number format.
 */
fun formatEstimate(megabytes: Double, locale: Locale = Locale.getDefault()): String {
    val value = if (megabytes >= 100) {
        megabytes.roundToInt().toString()
    } else {
        String.format(locale, "%.1f", megabytes)
    }
    return "~$value"
}
