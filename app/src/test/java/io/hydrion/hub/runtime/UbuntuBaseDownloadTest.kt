package io.hydrion.hub.runtime

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UbuntuBaseDownloadTest {
    @get:Rule val files = TemporaryFolder()
    private val image = UbuntuBaseArchive("arm64", "arm64-v8a",
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
    private val abis = listOf(image.androidAbi)
    private val mirror = "https://mirror.example/path/root.tar.gz?version=1"
    private val directory get() = File(files.root, "ubuntu-base")
    private val archive get() = File(directory, image.filename)

    private fun server(code: Int = 200, handle: (Interceptor.Chain) -> ResponseBody): UbuntuBaseDownload {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().code(code).request(chain.request()).protocol(Protocol.HTTP_1_1)
                .message("Fixture").body(handle(chain)).build()
        }.build()
        return UbuntuBaseDownload(files.root, http, listOf(image), 3)
    }

    private fun body(value: String, length: Long = -1) = Buffer().writeUtf8(value).asResponseBody(null, length)

    @Test fun followsAbiPriorityAndOnlyUsesPublishedDefaults() {
        assertEquals("https://cdimage.ubuntu.com/ubuntu-base/releases/26.04/release/ubuntu-base-26.04.1-base-arm64.tar.gz",
            defaultUbuntuBase(abis)?.downloadUrl)
        assertEquals("https://cdimage.ubuntu.com/ubuntu-base/releases/26.04/release/ubuntu-base-26.04.1-base-amd64.tar.gz",
            defaultUbuntuBase(listOf("x86_64", "arm64-v8a"))?.downloadUrl)
        assertNull(defaultUbuntuBase(listOf("x86", "armeabi-v7a")))
        assertNull(defaultUbuntuBase(emptyList()))
        assertEquals(mirror, ubuntuArchiveUrl("  $mirror  ").toString())
        for (bad in listOf("", "http://mirror.example/base", "file:///etc/hosts", "https://name:password@example.org/a",
            "https://mirror.example/base#token", "https://bad\\name/base", "https://bad\nname/base", "https://")) {
            assertNull(bad, ubuntuArchiveUrl(bad))
        }
    }

    @Test fun verifiesExactBytesFromAnEditableAddressAndRechecksPrivateCopy() = runBlocking {
        val request = AtomicReference<Request>()
        val client = server { request.set(it.request()); body("abc", 3) }
        val updates = mutableListOf<Pair<Long, Long?>>()
        assertFalse(client.cached(image))
        val checked = client.fetch(mirror, abis) { got, size -> updates.add(got to size) }
        assertEquals(ArchiveMatch.Published(image, true), checked)
        assertEquals(mirror, request.get().url.toString())
        assertEquals("identity", request.get().header("Accept-Encoding"))
        assertNull(request.get().header("Authorization"))
        assertNull(request.get().header("Cookie"))
        assertEquals(3L to 3L, updates.last())
        assertEquals(listOf(image.filename), directory.list()?.toList())
        assertEquals("abc", archive.readText())
        assertTrue(client.cached(image))
        archive.writeText("xyz")
        assertFalse(client.cached(image))
        assertTrue(client.fetch(image.downloadUrl, abis) { _, _ -> } is ArchiveMatch.Published)
        assertEquals("abc", archive.readText())
    }

    @Test fun failedRequestsAndMismatchedArchivesNeverReplaceTheGoodCopy() = runBlocking {
        suspend fun get(client: UbuntuBaseDownload, device: List<String> = abis) = client.fetch(mirror, device) { _, _ -> }
        assertEquals(ArchiveMatch.Published(image, true), get(server { body("abc") }))
        assertEquals(ArchiveMatch.Unknown, get(server { body("ab") }))
        assertEquals(ArchiveMatch.Unknown, get(server { body("xyz") }))
        assertEquals(ArchiveMatch.TooLarge, get(server { body("abcd") }))
        assertEquals(ArchiveMatch.TooLarge, get(server { body("abc", 12) }))
        assertEquals(ArchiveMatch.Published(image, false), get(server { body("abc") }, listOf("x86_64")))
        for (client in listOf(server(302) { body("abc") }, server(404) { body("abc") },
            server(206) { body("abc") }, server { body("abc", 2) }, server { throw IOException("Interrupted transfer") })) {
            try { get(client); fail("Fail closed on HTTP, truncation or network error") }
            catch (_: IOException) { }
        }
        assertEquals(listOf(image.filename), directory.list()?.toList())
        assertEquals("abc", archive.readText())
    }

    @Test fun cancellationStopsTheRequestAndDiscardsThePartialFile() = runBlocking {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val call = AtomicReference<Call>()
        val client = server { chain ->
            call.set(chain.call())
            object : ForwardingSource(Buffer().writeUtf8("abc")) {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    reading.countDown()
                    if (!release.await(5, TimeUnit.SECONDS)) throw IOException("Timed out")
                    return super.read(sink, byteCount)
                }
                override fun close() { super.close(); closed.countDown() }
            }.buffer().asResponseBody(null, 3)
        }
        val job = async(start = CoroutineStart.UNDISPATCHED) { client.fetch(mirror, abis) { _, _ -> } }
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertTrue(call.get().isCanceled())
        } finally { release.countDown() }
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        assertTrue(job.isCancelled)
        assertTrue(directory.list().isNullOrEmpty())
    }
}
