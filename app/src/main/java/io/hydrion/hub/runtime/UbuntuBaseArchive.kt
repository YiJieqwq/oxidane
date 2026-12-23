package io.hydrion.hub.runtime

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

internal data class UbuntuBaseArchive(val arch: String, val androidAbi: String, val digest: String) {
    val filename get() = "ubuntu-base-26.04.1-base-$arch.tar.gz"
    val downloadUrl get() = "https://cdimage.ubuntu.com/ubuntu-base/releases/26.04/release/$filename"
}

internal const val UBUNTU_ARCHIVE_LIMIT = 64L * 1024 * 1024

// Canonical's published SHA256SUMS for the 26.04.1 point release. These identify compressed
// bytes only; they do not grant execution or certify a provisioned Android installation.
// https://cdimage.ubuntu.com/ubuntu-base/releases/26.04/release/SHA256SUMS
internal val ubuntuBase260401 = listOf(
    UbuntuBaseArchive("arm64", "arm64-v8a", "5a1906794ced63a71a8119c3f211ef5f0bbe0a243001b4bbd41fdf80c5b219fd"),
    UbuntuBaseArchive("amd64", "x86_64", "a496a960472ce474a59590b8987d3a1135d3cbef1991f3b1abe8cacfea8bf85a"),
)

internal fun defaultUbuntuBase(supportedAbis: List<String>): UbuntuBaseArchive? =
    supportedAbis.firstNotNullOfOrNull { abi -> ubuntuBase260401.find { it.androidAbi == abi } }

internal sealed interface ArchiveMatch {
    data class Published(val image: UbuntuBaseArchive, val matchesDeviceAbi: Boolean) : ArchiveMatch
    data object Unknown : ArchiveMatch
    data object TooLarge : ArchiveMatch
}

internal suspend fun inspectUbuntuBase(
    open: () -> InputStream, supportedAbis: List<String>, candidates: List<UbuntuBaseArchive> = ubuntuBase260401,
    byteLimit: Long = UBUNTU_ARCHIVE_LIMIT,
): ArchiveMatch = runInterruptible(Dispatchers.IO) {
    open().use { readUbuntuBase(it, supportedAbis, candidates, byteLimit) }
}

// The private staging file receives exactly the compressed bytes hashed by the local picker.
internal fun readUbuntuBase(
    stream: InputStream, supportedAbis: List<String>, candidates: List<UbuntuBaseArchive>,
    byteLimit: Long, output: OutputStream? = null, progress: (Long) -> Unit = {},
): ArchiveMatch {
    val hash = MessageDigest.getInstance("SHA-256")
    var total = 0L
    val buffer = ByteArray(32 * 1024)
    while (true) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val n = stream.read(buffer)
        if (n < 0) break
        check(n > 0)
        total += n
        if (total > byteLimit) return ArchiveMatch.TooLarge
        hash.update(buffer, 0, n)
        output?.write(buffer, 0, n)
        progress(total)
    }
    val digest = hash.digest().joinToString("") { "%02x".format(it) }
    val image = candidates.firstOrNull { it.digest == digest } ?: return ArchiveMatch.Unknown
    return ArchiveMatch.Published(image, image.androidAbi in supportedAbis)
}
