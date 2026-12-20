package io.hydrion.hub.ui.stickers

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R

// One optical weight for the small line icons. The 24 dp viewport includes the breathing room.
private fun outline(name: String, data: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
    .addPath(PathParser().parsePathString(data).toNodes(), stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.6f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
    .build()

private const val ring = "M21.25 12a9.25 9.25 0 1 1 -18.5 0a9.25 9.25 0 1 1 18.5 0z "
internal val recentIcon = outline("Clock", ring + "M12 6.6v5.7l3.7 2.2")
internal val emojiSections = listOf(
    R.string.sticker_recent to recentIcon,
    R.string.sticker_people to outline("Smile", ring +
        "M8.8 10v.45M15.2 10v.45M8 14.2Q12 19 16 14.2"),
    R.string.sticker_body to outline("Hand",
        "M8 13.5V6a1.5 1.5 0 0 1 3 0v4.5V4a1.5 1.5 0 0 1 3 0v6.5V5.4a1.5 1.5 0 0 1 3 0v6V8a1.5 1.5 0 0 1 3 0v5" +
            "c0 5-2.4 8.3-7.3 8.3-3 0-4.9-1.6-6.5-4L3 12.1c-.9-1.8 1.2-3.2 2.6-1.6z"),
    R.string.sticker_nature to outline("Cat",
        "M4.3 11V4.2q0-1.5 1.4-.7l4.1 3.1a13 13 0 0 1 4.4 0l4.1-3.1q1.4-.8 1.4.7V11" +
            "C23 16 18.9 21 12 21S1 16 4.3 11zM8.4 12.3v.6M15.6 12.3v.6M11.4 15.8l.6.6.6-.6M2 14l2 .6M22 14l-2 .6"),
    R.string.sticker_food to outline("Apple",
        "M12 8.3C5.4 4 1 10.1 5.3 18.2c2.7 5.2 4.2 2.3 6.7 2.3s4 2.9 6.7-2.3C23 10.1 18.6 4 12 8.3z" +
            "M12 8.3q-.2-3.3-2.6-5M13 6q.1-3.6 4.5-4Q17.1 5.9 13 6z"),
    R.string.sticker_activities to outline("Ball", ring +
        "M4 7c4 1.2 6 7 2.2 12M17.8 5C14 10 16 15.8 20 17"),
    R.string.sticker_travel to outline("Car",
        "M3 12l2.6-6.3Q6.1 4.5 8 4.5h8q1.9 0 2.4 1.2L21 12v6.3q0 1.2-1.2 1.2h-1.6q-1.2 0-1.2-1.2V17H7v1.3" +
            "q0 1.2-1.2 1.2H4.2Q3 19.5 3 18.3zM3 11h18M6.5 14h1M16.5 14h1"),
    R.string.sticker_objects to outline("Bulb",
        "M9 17c0-3.5-4-4.1-4-8a7 7 0 0 1 14 0c0 3.9-4 4.5-4 8zM10 20.6h4M12 16.5v-5L10 10m2 1.5 2-1.5"),
    R.string.sticker_symbols to outline("Heart",
        "M12 20.5 4.5 13C-1.5 6.3 7 0 12 6.4 17 0 25.5 6.3 19.5 13z"),
    R.string.sticker_flags to outline("Flag",
        "M5 21V4c6-4 8 4 15 0v10c-7 4-9-4-15 0"),
)
