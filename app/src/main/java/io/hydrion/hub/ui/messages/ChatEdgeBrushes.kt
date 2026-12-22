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

    // Always work inward from the viewport edge. Anchor the S-curve at the visible
    // capsule so a taller composer stretches only the portion behind the controls.
    private fun chatGradient(start: Float, end: Float, edge: Float): Brush {
        val reach = 1f - edge
        return Brush.verticalGradient(
            0f to background.copy(alpha = .95f),
            edge * .25f to background.copy(alpha = .90f),
            edge * .50f to background.copy(alpha = .76f),
            edge * .75f to background.copy(alpha = .57f),
            edge to background.copy(alpha = .35f),
            edge + reach * .25f to background.copy(alpha = .21f),
            edge + reach * .50f to background.copy(alpha = .10f),
            edge + reach * .75f to background.copy(alpha = .03f),
            1f to clear, startY = start, endY = end,
        )
    }

    fun top(bands: ChatFadeBands): Brush {
        val previous = topBands
        if (previous == null || previous.style != bands.style ||
            previous.topLength != bands.topLength || previous.headerStop != bands.headerStop) {
            val header = bands.headerStop
            topGradient = when (bands.style) {
                EdgeFadeStyle.Chat -> chatGradient(0f, bands.topLength, header)
                EdgeFadeStyle.Timeline -> Brush.verticalGradient(
                    0f to background.copy(alpha = .74f), header * .4f to background.copy(alpha = .54f),
                    header * .76f to background.copy(alpha = .18f), header to background.copy(alpha = .04f),
                    1f to clear, endY = bands.topLength,
                )
                EdgeFadeStyle.Standard -> Brush.verticalGradient(
                    0f to background, header * .45f to background.copy(alpha = .94f),
                    header * .88f to background.copy(alpha = .90f),
                    header to background.copy(alpha = ChatEdgeFade.HeaderEdgeAlpha),
                    (header + (1f - header) * ChatEdgeFade.TopTailStop) to background.copy(alpha = ChatEdgeFade.TopTailAlpha),
                    1f to clear, endY = bands.topLength,
                )
            }
            topBands = bands
        }
        return topGradient
    }

    fun bottom(bands: ChatFadeBands, viewportHeight: Float): Brush {
        val previous = bottomBands
        if (previous == null || previous.style != bands.style || bottomViewportHeight != viewportHeight ||
            previous.bottomLength != bands.bottomLength || previous.capsuleTopStop != bands.capsuleTopStop ||
            (bands.style != EdgeFadeStyle.Chat && previous.capsuleBottomStop != bands.capsuleBottomStop)) {
            val start = viewportHeight - bands.bottomLength
            bottomGradient = if (bands.style == EdgeFadeStyle.Chat) {
                chatGradient(viewportHeight, start, 1f - bands.capsuleTopStop)
            } else {
                val timeline = bands.style == EdgeFadeStyle.Timeline
                val stops = buildList {
                    add(0f to clear)
                    add(bands.capsuleTopStop to background.copy(alpha = if (timeline) .26f else .82f))
                    add(bands.capsuleBottomStop to background.copy(alpha = if (timeline) .64f else .88f))
                    if (bands.capsuleBottomStop < 1f) add(1f to background)
                }
                Brush.verticalGradient(*stops.toTypedArray(), startY = start, endY = viewportHeight)
            }
            bottomBands = bands
            bottomViewportHeight = viewportHeight
        }
        return bottomGradient
    }
}
