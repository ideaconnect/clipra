package tech.idct.clipra.core.engine.export

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.Muxer
import androidx.media3.transformer.Codec
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.InAppMp4Muxer
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import tech.idct.clipra.core.engine.media.Cutouts
import tech.idct.clipra.core.engine.media.DecodedSounds
import tech.idct.clipra.core.engine.media.Loudness
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.engine.media.ProjectMediaResolver
import tech.idct.clipra.core.engine.media.ReversedSounds
import tech.idct.clipra.core.engine.media.SoundAnalyzer
import tech.idct.clipra.core.engine.media.Stabilizer
import tech.idct.clipra.core.engine.media.VoiceCleaner
import tech.idct.clipra.core.engine.render.CompositionFactory
import tech.idct.clipra.core.engine.render.LayerCompositor
import tech.idct.clipra.core.engine.render.PauseGate
import tech.idct.clipra.core.engine.render.ProjectRender
import tech.idct.clipra.core.engine.render.RenderTimeline
import tech.idct.clipra.core.engine.render.StillRenderer
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.export.ExportSettings
import tech.idct.clipra.core.model.export.SoundFormat
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Why an export failed, in words the export screen can show. */
enum class ExportFailure {
    /** The encoder can't do this codec, size or frame rate. */
    Unsupported,

    /** A clip's media couldn't be read. */
    MissingMedia,

    /** No room left to save the video or the sound. */
    Storage,
    Other,
}

class ExportFailedException(val failure: ExportFailure, cause: Throwable? = null) :
    Exception(failure.name, cause)

/**
 * Renders a project from its original media (#57): the same layer compositor as the preview, at
 * the export size, frame rate, codec and bitrate of [ExportSettings], with Transformer. The video
 * is written to a cache file, then published to MediaStore in Movies/Clipra. Cleaned voices
 * (#39), person masks (#50), the stabilization analysis (#54) and reversed clips' sound (#22)
 * that are not ready yet are made first, so the export never has the noisy sound, an uncut or
 * unsteadied clip (#304) or a silent reversed clip, and normalized clips (#37) are measured on
 * the sound they play, so they land on their target. Below Android 12 the media's sound decoded
 * to PCM (#268) is made first too, so the export mixes the samples the preview played.
 *
 * A project that is only sound (`Project.isSoundOnly`, #523) renders the same mix without a
 * picture into a sound file, published in Music/Clipra. Nothing that only the picture needs is
 * made for it.
 */
@OptIn(UnstableApi::class)
class ExportRenderer(
    private val context: Context,
    private val cache: MediaCache,
    private val voices: VoiceCleaner? = null,
    private val cutouts: Cutouts? = null,
    private val stabilizer: Stabilizer? = null,
) {
    private val reversedSounds = ReversedSounds(context, cache)
    private val decodedSounds = DecodedSounds(context, cache)
    private val files = MediaStoreFiles(context.contentResolver)

    /**
     * The rendered file, before it is published. [leftOutClips] are the clips it was made
     * without, because their media couldn't be read (#212), photos that turned out so only when
     * they were to show included (#534). A sound file (#523) is 0 × 0.
     */
    data class Rendered(val file: File, val width: Int, val height: Int, val leftOutClips: Int = 0)

    /**
     * Renders [project] to a cache file. [onProgress] gets 0 to 1 on the main thread; closing
     * [gate] pauses, the preparation before the render as well (#323). Cancelling the coroutine
     * cancels the export.
     */
    suspend fun render(
        project: Project,
        settings: ExportSettings,
        gate: PauseGate,
        onProgress: (Float) -> Unit,
    ): Rendered {
        val soundOnly = project.isSoundOnly
        // The preparation's one stop check (#323): a pause holds each step where a cancel stops
        // it, and a cancel ends that hold also when nobody opens the gate.
        val export = currentCoroutineContext()
        val stopped = gate.stopCheck { !export.isActive }
        voices?.let { prepareVoices(it, project, stopped) }
        if (!soundOnly) {
            cutouts?.let { prepareCutouts(it, project, stopped) }
            // The analysis is CPU work, as in its worker.
            stabilizer?.let { withContext(Dispatchers.Default) { it.prepareAll(project, stopped) } }
        }
        // After the voices: a reversed clip plays its cleaned voice back to front.
        withContext(Dispatchers.IO) { reversedSounds.requestAll(project, stopped) }
        // Below Android 12 the clips play their media's sound decoded to PCM, as in the preview.
        withContext(Dispatchers.IO) { decodedSounds.prepareAll(project, stopped) }
        // After the voices too: a normalized clip is measured on the sound it plays.
        val measured = withContext(Dispatchers.IO) { measured(project, stopped) }
        // The clips the timeline was built without, for the Saved screen (#212). The user may
        // have chosen to export without them, or their files went after the check.
        val leftOut = withContext(Dispatchers.IO) {
            MissingOriginals.leftOut(context, cache, settings.drawn(project)).size
        }
        return if (soundOnly) {
            renderSound(measured, settings, gate, leftOut, onProgress)
        } else {
            renderVideo(measured, settings, gate, leftOut, onProgress)
        }
    }

    private suspend fun renderVideo(
        project: Project,
        settings: ExportSettings,
        gate: PauseGate,
        leftOut: Int,
        onProgress: (Float) -> Unit,
    ): Rendered {
        val size = settings.outputSize(project)
        val timeline = timeline(project, settings)
        // How far the video is, from the frames drawn (#183). Transformer's own progress is the
        // average of every sequence's, and the sound's are done long before the picture, so it
        // stood at half after seconds and crawled from there.
        val drawnUs = AtomicLong(0)
        // A photo is read when it shows (#534), so one that is gone by then, or is no picture,
        // leaves a hole. Videos report here as well, such as one whose picture starts late.
        val photos = project.layers.flatMap { it.clips }
            .filter { it.type == ClipType.Photo }.mapTo(HashSet()) { it.id }
        val undrawn = ConcurrentHashMap.newKeySet<String>()
        val listener = object : LayerCompositor.Listener {
            override fun onFrameDrawn(presentationTimeUs: Long, drawTimeNs: Long) =
                drawnUs.set(presentationTimeUs)

            override fun onPictureMissing(clipId: String) {
                if (clipId in photos) undrawn += clipId
            }
        }
        val composition = withContext(Dispatchers.IO) {
            CompositionFactory.create(context, timeline, gate = gate, listener = listener)
        }
        val output = cacheFile(project, "mp4")
        val target = Target(
            output,
            videoMimeType = settings.codec.mimeType,
            audioMimeType = MimeTypes.AUDIO_AAC,
            encoders = encoderFactory(settings),
            // The default muxer, with the export's own creation time and none of its clips' tags.
            muxers = InAppMp4Muxer.Factory(ExportMetadata()),
        )
        transform(composition, target, gate, timeline.durationUs, drawnUs::get, onProgress)
        return Rendered(output, size.width, size.height, leftOut + undrawn.size)
    }

    /**
     * The mix alone, in a sound file (#523). Media3 fails on a composition without a sequence, so
     * an export of which every sound is missing ends here.
     */
    private suspend fun renderSound(
        project: Project,
        settings: ExportSettings,
        gate: PauseGate,
        leftOut: Int,
        onProgress: (Float) -> Unit,
    ): Rendered {
        val timeline = soundTimeline(project, settings)
        val composition = withContext(Dispatchers.IO) {
            CompositionFactory.createSound(context, timeline)
        } ?: throw ExportFailedException(ExportFailure.MissingMedia)
        val output = cacheFile(project, settings.soundFormat.extension)
        val muxer = WavMuxerFactory(gate)
        val target = Target(
            output,
            videoMimeType = null,
            audioMimeType = MimeTypes.AUDIO_RAW,
            encoders = PcmEncoderFactory(settings.soundRate),
            muxers = muxer,
        )
        transform(composition, target, gate, timeline.durationUs, muxer::writtenUs, onProgress)
        return Rendered(output, width = 0, height = 0, leftOutClips = leftOut)
    }

    /** The file [project] renders to, not there yet. */
    private fun cacheFile(project: Project, extension: String): File =
        File(context.cacheDir, "exports/${project.id}.$extension").apply {
            parentFile?.mkdirs()
            delete()
        }

    /** What Transformer writes: [file], and how. No [videoMimeType] for a sound (#523). */
    private class Target(
        val file: File,
        val videoMimeType: String?,
        val audioMimeType: String,
        val encoders: Codec.EncoderFactory,
        val muxers: Muxer.Factory,
    )

    /**
     * Runs Transformer on [composition] into [target]. [onProgress] gets the share of
     * [durationUs] that [renderedUs] has reached.
     */
    private suspend fun transform(
        composition: Composition,
        target: Target,
        gate: PauseGate,
        durationUs: Long,
        renderedUs: () -> Long,
        onProgress: (Float) -> Unit,
    ) {
        val output = target.file
        val main = Handler(Looper.getMainLooper())
        var transformer: Transformer? = null
        val poll = object : Runnable {
            override fun run() {
                if (transformer == null) return
                onProgress((renderedUs().toFloat() / durationUs).coerceIn(0f, 1f))
                main.postDelayed(this, PROGRESS_INTERVAL_MS)
            }
        }
        try {
            suspendCancellableCoroutine { continuation ->
                main.post {
                    transformer = buildTransformer(continuation, target).also {
                        it.start(composition, output.path)
                    }
                    main.post(poll)
                }
                continuation.invokeOnCancellation {
                    // Transformer's cancel waits for its threads, and one of them may be held at
                    // the gate. After it nothing writes to the file any more.
                    main.post {
                        transformer?.cancel()
                        output.delete()
                    }
                    gate.open()
                }
            }
        } finally {
            main.removeCallbacks(poll)
        }
    }

    /**
     * Copies [file] into the gallery (Movies/Clipra), or a [sound] file into Music/Clipra (#523),
     * as [displayName]; returns its content URI.
     * The file stays, for the extras made from it (#59); the caller deletes it. It is dated now
     * (#219). MediaProvider reads the date from the MP4 again when it scans the file (on API 29
     * and 37 as soon as it is no longer pending), so the file carries the same date
     * ([ExportMetadata]).
     *
     * [inserted] gets the URI before the video is shown. A cancel while it is copied deletes it
     * again, unseen (#287); one that comes after it was shown is the caller's to undo, with that
     * URI. [deleted] gets the URI once [MediaStoreFiles.save] has deleted that row itself, so the
     * caller does not delete it again.
     */
    suspend fun publish(
        file: File,
        displayName: String,
        sound: SoundFormat? = null,
        inserted: (Uri) -> Unit = {},
        deleted: (Uri) -> Unit,
    ): Uri {
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            if (sound == null) {
                put(MediaStore.Video.Media.MIME_TYPE, MimeTypes.VIDEO_MP4)
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Clipra")
                put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
            } else {
                put(MediaStore.Audio.Media.MIME_TYPE, sound.mimeType)
                put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/Clipra")
            }
        }
        val collection = if (sound == null) {
            MediaStore.Video.Media.getContentUri(volume)
        } else {
            MediaStore.Audio.Media.getContentUri(volume)
        }
        return try {
            files.save(collection, values, inserted, deleted) { out ->
                file.inputStream().use { MediaStoreFiles.copy(it, out) }
            }
        } catch (e: IOException) {
            throw ExportFailedException(ExportFailure.Storage, e)
        }
    }

    /**
     * The frame at [ExportSettings.coverUs] as the video shows it, at the export size: the cover
     * saved next to it (#59).
     */
    suspend fun cover(project: Project, settings: ExportSettings): Bitmap {
        val timeline = timeline(project, settings)
        val stills = StillRenderer(context)
        try {
            val at = settings.coverUs.coerceIn(0, maxOf(0, timeline.durationUs - 1))
            return stills.render(timeline, at)
        } finally {
            stills.release()
        }
    }

    /** The project at the export size from original media, captions only when burned in. */
    private fun timeline(project: Project, settings: ExportSettings): RenderTimeline {
        val size = settings.outputSize(project)
        val media = ProjectMediaResolver(
            context,
            cache,
            forExport = true,
            maxImageSide = maxOf(size.width, size.height),
        )
        return ProjectRender.timeline(
            settings.drawn(project),
            media,
            size.width,
            size.height,
            settings.frameRate.fps,
        )
    }

    /**
     * The sound of [project] at the project's length (#523). Hidden layers may still hold photos
     * and texts; no picture is read or drawn for them.
     */
    private fun soundTimeline(project: Project, settings: ExportSettings): RenderTimeline {
        val sounds = project.copy(
            layers = project.layers.map { layer ->
                layer.copy(
                    clips = layer.clips.filter {
                        it.type == ClipType.Audio || it.type == ClipType.Video
                    },
                )
            },
        )
        return timeline(sounds, settings).copy(durationUs = project.durationUs)
    }

    private fun buildTransformer(
        continuation: CancellableContinuation<Unit>,
        target: Target,
    ): Transformer = Transformer.Builder(context)
        .apply { target.videoMimeType?.let(::setVideoMimeType) }
        .setAudioMimeType(target.audioMimeType)
        .setEncoderFactory(target.encoders)
        .setMuxerFactory(target.muxers)
        // A paused export sends no samples for a while; that is not an error.
        .setMaxDelayBetweenMuxerSamplesMs(C.TIME_UNSET)
        .addListener(object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                if (continuation.isActive) continuation.resume(Unit)
            }

            override fun onError(
                composition: Composition,
                exportResult: ExportResult,
                exportException: ExportException,
            ) {
                if (continuation.isActive) {
                    // Transformer has closed the file by now, so a failed export's goes (#526).
                    target.file.delete()
                    continuation.resumeWithException(
                        ExportFailedException(
                            failureOf(exportException),
                            exportException,
                        ),
                    )
                }
            }
        })
        .build()

    /**
     * Media3's encoders at the export's bitrate, told its frame rate too: the canvas image has
     * none, and Media3 would tell the encoder 30 fps (#228).
     */
    private fun encoderFactory(settings: ExportSettings): Codec.EncoderFactory =
        FrameRateEncoderFactory(
            DefaultEncoderFactory.Builder(context)
                .setRequestedVideoEncoderSettings(
                    VideoEncoderSettings.Builder().setBitrate(settings.videoBitrate).build(),
                )
                .build(),
            settings.frameRate.fps.toFloat(),
        )

    private fun failureOf(e: ExportException): ExportFailure = when (e.errorCode) {
        ExportException.ERROR_CODE_ENCODER_INIT_FAILED,
        ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED,
        ExportException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        -> ExportFailure.Unsupported

        ExportException.ERROR_CODE_IO_FILE_NOT_FOUND,
        ExportException.ERROR_CODE_IO_NO_PERMISSION,
        ExportException.ERROR_CODE_IO_UNSPECIFIED,
        -> ExportFailure.MissingMedia

        ExportException.ERROR_CODE_MUXING_FAILED -> ExportFailure.Storage

        else -> ExportFailure.Other
    }

    /**
     * Every clip's cleaned voice (#39) and noise reduction (#38), made now where the background
     * work has not finished. [stopped] is the export's stop check: a pause holds before each
     * clip and between the cleanup's batches (#323).
     */
    private suspend fun prepareVoices(
        cleaner: VoiceCleaner,
        project: Project,
        stopped: () -> Boolean,
    ) = withContext(Dispatchers.Default) {
        for (clip in project.layers.flatMap { it.clips }) {
            val cleanup = clip.audio.voiceCleanup
            val noise = clip.audio.noiseReduction
            if (cleanup == null && noise == null) continue
            val asset = clip.source?.let { project.asset(it.mediaId) } ?: continue
            if (!asset.hasAudio && clip.type != ClipType.Audio) continue
            pausePoint(stopped)
            cleaner.prepare(asset, cleanup, noise, stopped)
        }
        // The speech of every voice that ducks the others (#40), and of every clip with
        // sound when one ducks under all speech.
        val analyzer = SoundAnalyzer(cache, cleaner)
        for (clip in project.layers.flatMap { it.clips }) {
            if (clip.audio.ducking == null) continue
            val asset = clip.source?.let { project.asset(it.mediaId) } ?: continue
            pausePoint(stopped)
            analyzer.prepareSpeech(asset)
        }
        pausePoint(stopped)
        analyzer.requestSpeech(project, stopped)
    }

    /**
     * [project] with every normalized clip (#37) measured on what the export plays: its cleaned
     * or noise-reduced voice (#38, #39), else its original media, over the clip's own stretch.
     * A clip keeps the loudness of its last measurement, which may be of the noisy recording
     * (the cleanup finished after it) or of a stretch it was trimmed from since; normalizing from
     * that misses the target by what the cleanup took away, up to 23 LU on noisy phone footage
     * (#35). A clip that can't be measured keeps what it has. [stopped] is asked before each
     * clip: a pause holds there (#323), and after a cancel the clips left keep what they have.
     */
    private fun measured(project: Project, stopped: () -> Boolean): Project {
        val clips = project.layers.flatMap { it.clips }
        if (clips.none { it.audio.loudnessTarget != null }) return project
        val media = ProjectMediaResolver(context, cache, forExport = true, maxImageSide = 0)
        return project.copy(
            layers = project.layers.map { layer ->
                layer.copy(
                    clips = layer.clips.map { if (stopped()) it else measured(project, it, media) },
                )
            },
        )
    }

    private fun measured(project: Project, clip: Clip, media: ProjectMediaResolver): Clip {
        val audio = clip.audio
        val source = clip.source
        if (audio.loudnessTarget == null || source == null) return clip
        val asset = project.asset(source.mediaId) ?: return clip
        if (clip.type == ClipType.Video && !asset.hasAudio) return clip
        val voice = if (audio.voiceCleanup != null || audio.noiseReduction != null) {
            media.voice(asset, audio.voiceCleanup, audio.noiseReduction)
        } else {
            null
        }
        val path = voice ?: media.source(asset) ?: return clip
        val measured = runCatching {
            Loudness.measure(context, path, source.inPointUs, source.outPointUs)
        }.getOrNull() ?: return clip
        return clip.copy(
            audio = audio.copy(measuredLufs = measured.lufs, truePeakDb = measured.truePeakDb),
        )
    }

    /**
     * The person masks (#50) of every cut-out clip, made now where the background work hasn't.
     * [stopped] is the export's stop check: a pause holds before each clip and between the
     * masks' batches (#323).
     */
    private suspend fun prepareCutouts(
        cutouts: Cutouts,
        project: Project,
        stopped: () -> Boolean,
    ) = withContext(Dispatchers.Default) {
        for (clip in project.layers.flatMap { it.clips }) {
            if (clip.cutout == null || clip.cutout?.key != null) continue
            val asset = clip.source?.let { project.asset(it.mediaId) } ?: continue
            pausePoint(stopped)
            cutouts.prepare(asset, stopped)
        }
    }

    /** Waits while the export is paused (#323), then stops it if it was cancelled. */
    private fun CoroutineScope.pausePoint(stopped: () -> Boolean) {
        stopped()
        ensureActive()
    }

    private companion object {
        const val PROGRESS_INTERVAL_MS = 250L
    }
}
