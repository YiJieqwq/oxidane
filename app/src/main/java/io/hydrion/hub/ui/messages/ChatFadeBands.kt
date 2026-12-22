package io.hydrion.hub.ui.messages

internal enum class EdgeFadeStyle(val belowHeaderDp: Float, val aboveComposerDp: Float) {
    Standard(ChatEdgeFade.BelowHeaderDp, ChatEdgeFade.AboveComposerDp),
    Timeline(4f, 10f),
    Chat(ChatEdgeFade.ChatReachDp, ChatEdgeFade.ChatReachDp),
}

internal data class ChatFadeBands(
    val topLength: Float,
    val bottomLength: Float,
    val headerStop: Float,
    val capsuleTopStop: Float,
    val capsuleBottomStop: Float,
    val style: EdgeFadeStyle = EdgeFadeStyle.Standard,
)

/** Portion of the chat edge fades visible between the floating header and composer. */
internal object ChatEdgeFade {
    const val ChatReachDp = 48f
    const val BelowHeaderDp = 56f
    const val AboveComposerDp = 28f
    const val ScrollRevealDp = 24f
    const val HeaderEdgeAlpha = .52f
    const val TopTailStop = .70f
    const val TopTailAlpha = .10f
    const val ComposerEdgeAlpha = .45f

    fun clearHeight(height: Float, density: Float) = minOf(96f * density, height / 3f)

    fun scaleToViewport(height: Float, topLength: Float, bottomLength: Float, density: Float): Float =
        ((height - clearHeight(height, density)) / (topLength + bottomLength).coerceAtLeast(1f)).coerceIn(0f, 1f)
}

/** Lengths are viewport pixels. Stops are relative to their own gradient. */
internal fun chatFadeBands(
    height: Float, headerHeight: Float, bottomBarHeight: Float,
    capsuleTop: Float?, capsuleBottom: Float?, density: Float, style: EdgeFadeStyle = EdgeFadeStyle.Standard,
): ChatFadeBands {
    val header = headerHeight.coerceIn(0f, height)
    // Global placement can briefly lag the IME's newest viewport. Use the measured
    // Scaffold bar until the visible capsule has a valid frame in this viewport.
    val valid = capsuleTop != null && capsuleBottom != null &&
        capsuleTop >= 0f && capsuleBottom <= height && capsuleBottom > capsuleTop
    val top = if (valid) requireNotNull(capsuleTop) else height - bottomBarHeight.coerceIn(0f, height)
    val bottom = if (valid) requireNotNull(capsuleBottom) else height
    // Split the available reading margin equally, even when the composer is much taller.
    val sharedReach = if (style == EdgeFadeStyle.Chat && header > 0f && top < height) {
        val room = top - header - ChatEdgeFade.clearHeight(height, density)
        (room / 2f).coerceIn(0f, ChatEdgeFade.ChatReachDp * density)
    } else null
    val belowHeader = sharedReach ?: (style.belowHeaderDp * density)
    val aboveComposer = sharedReach ?: (style.aboveComposerDp * density)
    val topLength = if (header > 0f) header + belowHeader else 0f
    val bottomLength = if (top < height) height - top + aboveComposer else 0f
    // In very tight spaces let the last half of the ramp recede behind the controls
    // instead of squeezing the transition from 35% to transparent into a hard line.
    val inset = if (sharedReach == null) 0f else
        (ChatEdgeFade.ChatReachDp * density / 2f - sharedReach).coerceIn(0f, minOf(header, bottom - top) / 2f)
    // Reserve a clear reading band when the keyboard or a multiline draft takes most of the window.
    val scale = ChatEdgeFade.scaleToViewport(height, topLength, bottomLength, density)
    return ChatFadeBands(
        topLength * scale, bottomLength * scale,
        if (topLength > 0f) (header - inset) / topLength else 0f,
        if (bottomLength > 0f) (aboveComposer + inset) / bottomLength else 0f,
        if (bottomLength > 0f) 1f - (height - bottom) / bottomLength else 0f,
        style,
    )
}
