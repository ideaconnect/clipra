package tech.idct.clipra.core.engine.render

import androidx.annotation.OptIn
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi

/**
 * Makes a clip's sound stereo before it joins the mix (#523). Media3 mixes in the format of the
 * first sound of the lowest layer that plays, so a mono one there, such as a voiceover or a
 * cleaned voice, made the whole mix mono, music included.
 *
 * The matrices are our own. Media3's from 3 to 6 channels (`createForConstantPower`, 1.11.1) list
 * their numbers by output, while [ChannelMixingMatrix] reads them by input, so a right front
 * would play on the left; and it has none for 7 and 8 channels, where the processor then fails.
 */
@OptIn(UnstableApi::class)
internal object StereoMix {
    /** How loud a channel is on the left and on the right. */
    private class Share(val left: Float, val right: Float)

    /** 3 dB down, as Android's own downmix has what isn't in front of a side. */
    private const val MINUS_3_DB = 0.7071f

    private val mono = listOf(Share(1f, 1f))
    private val front = listOf(Share(1f, 0f), Share(0f, 1f))
    private val center = Share(MINUS_3_DB, MINUS_3_DB)
    private val low = Share(0.5f, 0.5f)
    private val sides = listOf(Share(MINUS_3_DB, 0f), Share(0f, MINUS_3_DB))
    private val backCenter = Share(0.5f, 0.5f)
    private val surround = front + center + low + sides

    /** The channels of 1 to 8, in the order Android gives them. */
    private val layouts = listOf(
        mono,
        front,
        front + center,
        front + sides,
        front + center + sides,
        surround,
        surround + backCenter,
        surround + sides,
    )

    fun processor() = ChannelMixingAudioProcessor().apply {
        for (shares in layouts) {
            val byInput = shares.flatMap { listOf(it.left, it.right) }.toFloatArray()
            putChannelMixingMatrix(ChannelMixingMatrix(shares.size, 2, byInput))
        }
    }
}
