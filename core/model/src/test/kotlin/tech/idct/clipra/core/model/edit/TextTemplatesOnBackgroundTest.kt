package tech.idct.clipra.core.model.edit

import org.junit.Assert.assertEquals
import org.junit.Test
import tech.idct.clipra.core.model.Background
import tech.idct.clipra.core.model.TextColors
import tech.idct.clipra.core.model.TextSpec
import tech.idct.clipra.core.model.TextTemplate
import tech.idct.clipra.core.model.TextTemplates

/** New text cards take the project's background colour (#335), as the spec says. */
class TextTemplatesOnBackgroundTest {
    private val card = TextTemplates.builtIn.single { it.id == TextTemplates.CARD }

    /** Words colour to card colour, by background. */
    private val colours = mapOf(
        Background.Black to (TextColors.WHITE to TextColors.BLACK),
        Background.White to (TextColors.BLACK to TextColors.WHITE),
        Background.Yellow to (TextColors.BLACK to TextColors.YELLOW),
        Background.Blur to (TextColors.WHITE to TextColors.BLACK),
    )

    @Test
    fun theTextCardTakesEachBackgroundsColoursAndTheOthersComeBackUnchanged() {
        for ((background, pair) in colours) {
            val (words, cardColour) = pair
            val builtInOn = TextTemplates.builtInOn(background)
            val recoloured = builtInOn.single { it.id == TextTemplates.CARD }

            assertEquals(card.spec.copy(color = words, background = cardColour), recoloured.spec)
            assertEquals(card.y, recoloured.y)
            // The other five built-ins come back as they are, in the same order.
            assertEquals(
                TextTemplates.builtIn.filterNot { it.id == TextTemplates.CARD },
                builtInOn.filterNot { it.id == TextTemplates.CARD },
            )
        }
    }

    @Test
    fun onBlackIsTheBuiltInCardItself() {
        assertEquals(card, card.on(Background.Black))
    }

    @Test
    fun savedTemplatesKeepTheirColoursOnEveryBackground() {
        val savedCard = TextTemplate(
            TextTemplates.SAVED + "a",
            TextSpec("Lisbon", color = TextColors.YELLOW, background = TextColors.RED),
        )
        val savedWords = TextTemplate(TextTemplates.SAVED + "b", TextSpec("Day two"), y = 0.3f)

        for (background in Background.entries) {
            assertEquals(savedCard, savedCard.on(background))
            assertEquals(savedWords, savedWords.on(background))
        }
    }
}
