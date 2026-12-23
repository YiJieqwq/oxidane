package io.hydrion.hub.ui.settings

import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.runtime.UbuntuBaseArchive
import io.hydrion.hub.runtime.UbuntuBaseDownload
import io.hydrion.hub.ui.theme.HydrionTheme
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w360dp-h800dp-night")
class UbuntuDownloadDialogTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()
    @get:Rule val files = TemporaryFolder()

    @Test fun dismissDuringTransferCancelsTheCallAndLeavesNoArchive() {
        val image = UbuntuBaseArchive("arm64", "arm64-v8a",
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        val call = AtomicReference<Call>()
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            call.set(chain.call())
            val input = object : ForwardingSource(Buffer().writeUtf8("abc")) {
                private var first = true
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (first) {
                        first = false
                        return super.read(sink, 1)
                    }
                    if (!release.await(20, TimeUnit.SECONDS)) throw IOException("Timed out waiting for cancellation")
                    return super.read(sink, byteCount)
                }
                override fun close() { super.close(); closed.countDown() }
            }
            Response.Builder().request(chain.request()).code(200).protocol(Protocol.HTTP_1_1)
                .message("Test").body(input.buffer().asResponseBody(null, 3)).build()
        }.build()
        val download = UbuntuBaseDownload(files.root, client, listOf(image))
        val open = mutableStateOf(true)
        screen.runOnIdle {
            screen.activity.setContent {
                HydrionTheme {
                    if (open.value) UbuntuDownloadDialog(image, listOf(image.androidAbi), download,
                        onDismiss = { open.value = false }, onUse = { fail("Cancelled download selected") })
                }
            }
        }
        val confirm = hasText(screen.activity.getString(R.string.ubuntu_download_confirm)) and isEnabled()
        val status = screen.activity.getString(R.string.ubuntu_download_percent, 33)
        try {
            screen.waitUntil(10_000) { screen.onAllNodes(confirm).fetchSemanticsNodes().isNotEmpty() }
            screen.onNode(confirm).performClick()
            screen.waitUntil(10_000) { screen.onAllNodesWithText(status).fetchSemanticsNodes().isNotEmpty() }
            screen.onNodeWithText(screen.activity.getString(R.string.ubuntu_download_confirm)).assertIsNotEnabled()
            screen.onNodeWithText(screen.activity.getString(R.string.settings_cancel)).performClick()
            screen.waitForIdle()
            assertFalse(open.value)
            assertTrue(call.get().isCanceled())
        } finally { release.countDown() }
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        screen.waitUntil(5_000) { files.root.resolve("ubuntu-base").list().isNullOrEmpty() }
    }

    @Test fun mirrorMismatchCanBeRetriedAndVerifiedBytesAreReusedOffline() {
        val image = UbuntuBaseArchive("arm64", "arm64-v8a",
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        val requests = ConcurrentLinkedQueue<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests.add(chain.request().url.toString())
            val body = if (requests.size == 1) "damaged" else "abc"
            Response.Builder().request(chain.request()).code(200).protocol(Protocol.HTTP_1_1)
                .message("Test").body(body.toResponseBody()).build()
        }.build()
        val download = UbuntuBaseDownload(files.root, client, listOf(image))
        var selected: UbuntuBaseArchive? = null
        val open = mutableStateOf(true)
        screen.runOnIdle {
            screen.activity.setContent {
                HydrionTheme {
                    if (open.value) UbuntuDownloadDialog(image, listOf(image.androidAbi), download,
                        onDismiss = { open.value = false }, onUse = { selected = it; open.value = false })
                }
            }
        }
        fun text(id: Int) = screen.activity.getString(id)
        fun await(matcher: SemanticsMatcher) = screen.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
        val confirm = hasText(text(R.string.ubuntu_download_confirm)) and isEnabled()
        val mirror = "https://mirror.example/ubuntu.tar.gz"
        await(confirm)
        assertTrue(requests.isEmpty())
        screen.onNode(hasSetTextAction() and hasText(text(R.string.ubuntu_download_url))).performTextReplacement(mirror)
        screen.onNode(confirm).performClick()
        await(hasText(text(R.string.ubuntu_archive_other)))
        assertNull(selected)
        screen.onNode(confirm).performClick()
        screen.waitUntil(10_000) { !open.value }
        screen.waitForIdle()
        assertEquals(image, selected)
        screen.runOnIdle { selected = null; open.value = true }
        await(hasText(text(R.string.ubuntu_download_cached)))
        screen.onNodeWithText(text(R.string.ubuntu_download_use)).performClick()
        screen.runOnIdle { assertEquals(image, selected) }
        assertEquals(listOf(mirror, mirror), requests.toList())
    }
}
