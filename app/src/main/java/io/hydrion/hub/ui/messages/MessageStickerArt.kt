package io.hydrion.hub.ui.messages

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import io.hydrion.hub.R
import io.hydrion.hub.model.MessageSticker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun MessageStickerArt(item: MessageSticker, modifier: Modifier = Modifier) = key(item.preview) {
    val label = stringResource(R.string.sticker_message_label, item.emoji.ifBlank { item.code })
    val thumb by produceState<Bitmap?>(null) {
        value = withContext(Dispatchers.Default) {
            runCatching {
                val bytes = Base64.decode(item.preview, Base64.NO_WRAP)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outMimeType == "image/webp" && bounds.outWidth in 1..320 && bounds.outHeight in 1..320)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size) else null
            }.getOrNull()
        }
    }
    val image = thumb
    val tagged = modifier.testTag("message-sticker-" + item.code)
    if (image != null) Image(image.asImageBitmap(), label, tagged, contentScale = ContentScale.Fit)
    else Text(item.emoji.ifBlank { item.code }, tagged)
}
