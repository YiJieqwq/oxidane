package io.hydrion.hub.ui.messages

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

/** Each visible edge reuses its gradient until that edge's own rendering inputs change. */
internal class ChatEdgeBrushes(private val background: Color) {
    private val clear = background.copy(alpha = 0f)
    private var topBands: ChatFadeBands? = null
    private var bottomBands: ChatFadeBands? = null
    private var bottomViewportHeight = 0f
    private lateinit var topGradient: Brush
    private lateinit var bottomGradient: Brush

    fun top(bands: ChatFadeBands): Brush {
        val previous = topBands
        if (previous == null || previous.floatingPills != bands.floatingPills || previous.topLength != bands.topLength || previous.headerStop != bands.headerStop) {
            val header = bands.headerStop
            // The chat controls carry their own contrast. Protect the status icons,
            // then fade out by the bottom of the capsules, before the first full line.
            topGradient = if (bands.floatingPills) Brush.verticalGradient(
                0f to background.copy(alpha = .74f), header * .4f to background.copy(alpha = .54f),
                header * .76f to background.copy(alpha = .18f), header to background.copy(alpha = .04f),
                1f to clear, endY = bands.topLength,
            ) else Brush.verticalGradient(
                0f to background, header * .45f to background.copy(alpha = .94f),
                header * .88f to background.copy(alpha = .90f),
                header to background.copy(alpha = ChatEdgeFade.HeaderEdgeAlpha),
                (header + (1f - header) * ChatEdgeFade.TopTailStop) to background.copy(alpha = ChatEdgeFade.TopTailAlpha),
                1f to clear, endY = bands.topLength,
            )
            topBands = bands
        }
        return topGradient
    }

    fun bottom(bands: ChatFadeBands, viewportHeight: Float): Brush {
        val previous = bottomBands
        if (previous == null || previous.floatingPills != bands.floatingPills || bottomViewportHeight != viewportHeight || previous.bottomLength != bands.bottomLength ||
            previous.capsuleTopStop != bands.capsuleTopStop || previous.capsuleBottomStop != bands.capsuleBottomStop) {
            val stops = buildList {
                add(0f to clear)
                add(bands.capsuleTopStop to background.copy(alpha = if (bands.floatingPills) .26f else .82f))
                add(bands.capsuleBottomStop to background.copy(alpha = if (bands.floatingPills) .64f else .88f))
                if (bands.capsuleBottomStop < 1f) add(1f to background)
            }
            bottomGradient = Brush.verticalGradient(
                *stops.toTypedArray(), startY = viewportHeight - bands.bottomLength, endY = viewportHeight,
            )
            bottomBands = bands
            bottomViewportHeight = viewportHeight
        }
        return bottomGradient
    }
}
