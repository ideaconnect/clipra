package tech.idct.clipra.feature.export

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import tech.idct.clipra.core.designsystem.ClipraTheme
import tech.idct.clipra.core.designsystem.component.ChoiceCard
import tech.idct.clipra.core.designsystem.component.ClipraIcon
import tech.idct.clipra.core.designsystem.component.Segment
import tech.idct.clipra.core.designsystem.component.SegmentedControl
import tech.idct.clipra.core.designsystem.icon.ClipraIcons
import tech.idct.clipra.core.model.export.ExportSettings
import tech.idct.clipra.core.model.export.SoundFormat

/**
 * The options of a project that is only sound (#523), in place of the picture's: the file's
 * format and its sample rate. WAV is the one format until there is an MP3 encoder (#524).
 */
@Composable
internal fun SoundOptions(settings: ExportSettings, onChange: (ExportSettings) -> Unit) {
    Section(stringResource(R.string.export_format)) {
        ChoiceCard(
            title = SoundFormat.Wav.label(),
            subtitle = stringResource(R.string.export_format_wav),
            selected = settings.soundFormat == SoundFormat.Wav,
            onClick = { onChange(settings.copy(soundFormat = SoundFormat.Wav)) },
            compact = true,
            modifier = Modifier.fillMaxWidth().testTag("format:${SoundFormat.Wav.name}"),
        )
    }
    Section(stringResource(R.string.export_sample_rate)) {
        SegmentedControl(
            segments = ExportSettings.SOUND_RATES.map { Segment(kilohertz(it)) },
            selectedIndex = ExportSettings.SOUND_RATES.indexOf(settings.soundRate),
            onSelect = { onChange(settings.copy(soundRate = ExportSettings.SOUND_RATES[it])) },
            monospace = true,
            modifier = Modifier.fillMaxWidth().testTag("sample-rate"),
        )
    }
}

internal fun SoundFormat.label(): String = when (this) {
    SoundFormat.Wav -> "WAV"
    SoundFormat.Mp3 -> "MP3"
}

/** "48 kHz" or "44.1 kHz", in the user's number format. */
@Composable
internal fun kilohertz(rate: Int): String = stringResource(
    R.string.export_kilohertz,
    if (rate % 1_000 == 0) "${rate / 1_000}" else "%.1f".format(rate / 1_000.0),
)

/** What a sound export makes: "WAV · 48 kHz · stereo". */
@Composable
internal fun soundLine(settings: ExportSettings): String = stringResource(
    R.string.export_sound_line,
    settings.soundFormat.label(),
    kilohertz(settings.soundRate),
)

/** Stands where a video shows its frame (#523). */
@Composable
internal fun SoundPicture(iconSize: Dp, modifier: Modifier = Modifier) {
    Box(modifier = modifier.testTag("sound-picture"), contentAlignment = Alignment.Center) {
        ClipraIcon(
            icon = ClipraIcons.Audio,
            contentDescription = null,
            tint = ClipraTheme.colors.textSecondary,
            size = iconSize,
        )
    }
}

/**
 * The saved sound (#523): play and pause where a video plays. It stops when Clipra is left, as
 * there is nothing on screen to say where the sound comes from.
 */
@Composable
internal fun SoundPreview(uri: Uri) {
    val context = LocalContext.current
    // Made at the first tap, so that a sound nobody plays holds no player.
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    var playing by remember { mutableStateOf(false) }
    DisposableEffect(uri) {
        onDispose { player?.release() }
    }
    LifecycleStartEffect(uri) {
        onStopOrDispose { player?.pause() }
    }
    fun toggle() {
        val current = player ?: ExoPlayer.Builder(context).build().also { made ->
            made.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    playing = isPlaying
                }

                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_ENDED) {
                        made.pause()
                        made.seekTo(0)
                    }
                }
            })
            made.setMediaItem(MediaItem.fromUri(uri))
            made.prepare()
            player = made
        }
        if (current.isPlaying) current.pause() else current.play()
    }
    SoundPlayer(playing, onToggle = ::toggle)
}

/** [SoundPreview] without its player. */
@Composable
internal fun SoundPlayer(playing: Boolean, onToggle: () -> Unit) {
    val colors = ClipraTheme.colors
    Box(
        modifier = Modifier.fillMaxSize().background(colors.surface),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            onClick = onToggle,
            modifier = Modifier
                .size(52.dp)
                .semantics { role = Role.Button }
                .testTag("play"),
            shape = CircleShape,
            color = colors.surfaceRaised,
            contentColor = colors.textPrimary,
        ) {
            Box(contentAlignment = Alignment.Center) {
                ClipraIcon(
                    icon = if (playing) ClipraIcons.Pause else ClipraIcons.Play,
                    contentDescription = stringResource(
                        if (playing) R.string.export_pause else R.string.export_play,
                    ),
                )
            }
        }
    }
}
