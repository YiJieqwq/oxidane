package io.hydrion.hub.provider

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun EffortHeaderLabels(caption: String, title: String, titleTint: Color) {
    Column(Modifier.padding(horizontal = 22.dp, vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(caption, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .75f),
            fontSize = 13.sp, lineHeight = 19.sp, letterSpacing = 0.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(title, Modifier.testTag("chat-model-effort-title").padding(top = 3.dp), color = titleTint,
            fontSize = 27.sp, lineHeight = 33.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
