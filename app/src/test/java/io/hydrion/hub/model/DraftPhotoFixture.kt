package io.hydrion.hub.model

import android.content.Context
import android.net.Uri
import java.io.File
import org.robolectric.Shadows.shadowOf

internal fun Context.draftPhotoUri(file: File): Uri {
    val photo = Uri.Builder().scheme("content").authority("${packageName}.fixture.draftphoto")
        .appendPath(file.name).build()
    // Preview and send each reopen the PNG through ContentResolver.
    shadowOf(contentResolver).registerInputStreamSupplier(photo) { file.inputStream() }
    return photo
}
