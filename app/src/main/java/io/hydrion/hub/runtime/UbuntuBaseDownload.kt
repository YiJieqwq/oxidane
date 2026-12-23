package io.hydrion.hub.runtime

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal fun ubuntuArchiveUrl(input: String): HttpUrl? {
    val raw = input.trim()
    if (!raw.startsWith("https://", ignoreCase = true) || raw.length > 4096 ||
        raw.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
    return raw.toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null
    }
}

// A URL is entered by the user. Do not forward chat credentials, follow redirects or accept
// a response filename. The official digest and device ABI decide what can be retained.
private val archiveClient by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.MINUTES).build()
}

internal class UbuntuBaseDownload(
    private val privateDir: File,
    private val client: Call.Factory = archiveClient,
    private val candidates: List<UbuntuBaseArchive> = ubuntuBase260401,
    private val limit: Long = UBUNTU_ARCHIVE_LIMIT,
) {
    // Downloaded archives are separate from provisioned roots and their trusted receipts.
    private val directory get() = privateDir.toPath().resolve("ubuntu-base")
    private fun archive(image: UbuntuBaseArchive) = directory.resolve(image.filename)

    suspend fun cached(image: UbuntuBaseArchive): Boolean = runInterruptible(Dispatchers.IO) {
        val path = archive(image)
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS) || !Files.isRegularFile(path, NOFOLLOW_LINKS)) return@runInterruptible false
        Files.newInputStream(path, NOFOLLOW_LINKS).use {
            readUbuntuBase(it, listOf(image.androidAbi), listOf(image), limit) == ArchiveMatch.Published(image, true)
        }
    }

    suspend fun fetch(
        address: String, abis: List<String>, onProgress: (bytes: Long, total: Long?) -> Unit,
    ): ArchiveMatch = suspendCancellableCoroutine { continuation ->
        val url = requireNotNull(ubuntuArchiveUrl(address))
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity").build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use { receive(it, abis, onProgress) { continuation.isActive } }
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                    return
                }
                continuation.resumeWith(Result.success(result))
            }
        })
    }

    private fun receive(response: Response, abis: List<String>, progress: (Long, Long?) -> Unit,
                        active: () -> Boolean): ArchiveMatch {
        if (response.code != 200) throw IOException("Ubuntu Base HTTP ${response.code}")
        val body = response.body ?: throw IOException("Missing archive")
        val total = body.contentLength().takeIf { it >= 0 }
        if (total != null && total > limit) return ArchiveMatch.TooLarge
        if (!active()) throw IOException("Cancelled")
        Files.createDirectories(directory)
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) throw IOException("Invalid download directory")
        val part = Files.createTempFile(directory, "download-", ".part")
        try {
            var received = 0L
            val match = Files.newOutputStream(part, NOFOLLOW_LINKS).use { out ->
                readUbuntuBase(body.byteStream(), abis, candidates, limit, out) { bytes ->
                    if (!active()) throw IOException("Cancelled")
                    received = bytes
                    progress(bytes, total)
                }
            }
            if (match !is ArchiveMatch.Published || !match.matchesDeviceAbi) return match
            if (total != null && received != total) throw IOException("Incomplete archive")
            if (!active()) throw IOException("Cancelled")
            Files.move(part, archive(match.image), ATOMIC_MOVE, REPLACE_EXISTING)
            return match
        } finally {
            Files.deleteIfExists(part)
        }
    }
}
