package io.hydrion.hub.model

import android.system.OsConstants
import androidx.annotation.Keep
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Path

@Keep
internal object ProjectNative {
    init { System.loadLibrary("oxidane_publish") }
    external fun renameExclusive(from: ByteArray, to: ByteArray): Int
}

/** A same-filesystem, atomic no-replace move. Never fall back to check-then-rename. */
internal object ProjectPublisher {
    fun publish(staged: Path, destination: Path) {
        val result = try {
            ProjectNative.renameExclusive(staged.toString().encodeToByteArray(throwOnInvalidSequence = true),
                destination.toString().encodeToByteArray(throwOnInvalidSequence = true))
        } catch (e: LinkageError) {
            throw IOException("Atomic project publication unavailable", e)
        }
        when (result) {
            0 -> return
            OsConstants.EEXIST -> throw FileAlreadyExistsException(destination.toString())
            else -> throw IOException("Atomic project publication failed (errno $result)")
        }
    }
}
