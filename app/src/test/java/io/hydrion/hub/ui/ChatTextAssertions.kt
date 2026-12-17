package io.hydrion.hub.ui

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals

internal fun assertChatTextStyle(style: TextStyle, weight: Int = 350) {
    assertEquals(16.sp, style.fontSize)
    assertEquals(FontWeight(weight), style.fontWeight)
}
