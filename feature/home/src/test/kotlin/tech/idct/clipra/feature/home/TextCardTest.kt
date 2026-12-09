package tech.idct.clipra.feature.home

import org.junit.Assert.assertEquals
import org.junit.Test
import tech.idct.clipra.core.model.Background
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.TextColors
import tech.idct.clipra.core.model.TextFonts
import tech.idct.clipra.core.model.TextSpec

/** Home's Text card quick action makes a card in the project's background colour (#335). */
class TextCardTest {
    private val colours = mapOf(
        Background.Black to (TextColors.WHITE to TextColors.BLACK),
        Background.White to (TextColors.BLACK to TextColors.WHITE),
        Background.Yellow to (TextColors.BLACK to TextColors.YELLOW),
        Background.Blur to (TextColors.WHITE to TextColors.BLACK),
    )

    @Test
    fun theCardTakesEachBackgroundsColours() {
        for ((background, pair) in colours) {
            val (words, cardColour) = pair
            val clip = textCard("Day one", background, id = "c")

            assertEquals(
                Clip(
                    id = "c",
                    type = ClipType.TextCard,
                    startUs = 0,
                    durationUs = 3_000_000L,
                    text = TextSpec(
                        text = "Day one",
                        font = TextFonts.BRICOLAGE,
                        weight = 800,
                        size = 0.08f,
                        color = words,
                        background = cardColour,
                    ),
                ),
                clip,
            )
        }
    }
}
