package io.hydrion.hub.stickers

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import io.hydrion.hub.ui.stickers.StickerViewModel
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StickerTransferTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private val calls = CopyOnWriteArrayList<String>()
    private val hold = CountDownLatch(1)
    private val failSecond = AtomicBoolean(true)
    private val response = packResponse(4).apply {
        repeat(4) { getJSONArray("stickers").getJSONObject(it).put("isVideo", false).put("isAnimated", false) }
    }
    private val image = ByteArrayOutputStream().apply {
        val tiny = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        check(tiny.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, this))
    }.toByteArray()

    private fun create() = ViewModelProvider(owner, object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                calls += path
                val lookup = path.endsWith("/My_pack")
                if (path.contains("original_3")) hold.await(5, TimeUnit.SECONDS)
                val failed = path.contains("original_1") && failSecond.compareAndSet(true, false)
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(if (failed) 503 else 200).message("fixture")
                    .body((if (lookup) response.toString().toByteArray() else image).toResponseBody()).build()
            }.build()
            return StickerViewModel(app, TelegramStickers(client)) as T
        }
    })[StickerViewModel::class.java]

    private fun until(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done()) {
            if (System.nanoTime() >= deadline) fail("Timed out. Requests $calls")
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
    }

    @After fun release() {
        hold.countDown()
        owner.viewModelStore.clear()
    }

    @Test fun singleSubsetPartialFailureAndRetryOnlyFetchMissingItems() {
        val vm = create()
        until { !vm.loadingLibrary }
        assertEquals(DEFAULT_STICKER_PROVIDER, vm.provider)
        assertTrue(calls.isEmpty())
        vm.lookup("https://t.me/addstickers/My_pack")
        until { !vm.loading }
        val keys = vm.pack!!.items.map { it.item.key }
        vm.download(setOf(keys.first()))
        until { vm.transfer == null }
        assertEquals(setOf(keys.first()), vm.saved.keys)
        vm.download(keys.take(3).toSet())
        until { vm.transfer == null }
        assertEquals(1, vm.failed)
        assertEquals(setOf(keys[0], keys[2]), vm.saved.keys)
        hold.countDown()
        vm.download(keys.toSet())
        until { vm.transfer == null }
        assertEquals(0, vm.failed)
        assertEquals(4, StickerStore(app).load().size)
        assertEquals(listOf(1, 2, 1, 1), keys.indices.map { i -> calls.count { "original_$i" in it } })
        vm.chooseProvider("")
        assertNull(vm.pack)
        vm.lookup("My_pack")
        assertEquals(6, calls.size)
        assertEquals(4, vm.saved.size)
        owner.viewModelStore.clear()
        val restored = create()
        until { !restored.loadingLibrary }
        assertEquals("", restored.provider)
        assertEquals(keys.toSet(), restored.saved.keys)
        assertEquals(6, calls.size)
    }

    @Test fun missingThumbnailWaitsForDownloadAndThenUsesTheSavedImage() {
        response.getJSONArray("stickers").getJSONObject(0).remove("thumbnailFileId")
        val vm = create()
        vm.lookup("My_pack")
        until { !vm.loading && !vm.loadingLibrary }
        val file = vm.pack!!.items.first()
        assertTrue(runCatching { kotlinx.coroutines.runBlocking { vm.thumbnail(file.item, file) } }.isFailure)
        assertEquals(listOf("/api/telegram/stickers/My_pack"), calls)

        vm.download(setOf(file.item.key))
        until { vm.transfer == null }
        val saved = vm.saved.getValue(file.item.key)
        assertEquals(image.size, saved.size)
        kotlinx.coroutines.runBlocking {
            assertEquals(Color.GREEN, vm.thumbnail(file.item, file).getPixel(1, 1))
            assertEquals(Color.GREEN, vm.thumbnail(saved, null, 512).getPixel(1, 1))
        }
        assertEquals(listOf("/api/telegram/stickers/My_pack", "/api/telegram/file/original_0/download"), calls)
    }

    @Test fun aStalePreviewCannotForwardAnIdToADifferentOrigin() {
        val vm = create()
        vm.lookup("My_pack")
        until { !vm.loading && !vm.loadingLibrary }
        val file = vm.pack!!.items.first()
        vm.chooseProvider("https://other.invalid")
        vm.lookup("My_pack")
        until { !vm.loading }
        assertTrue(runCatching { kotlinx.coroutines.runBlocking { vm.thumbnail(file.item, file) } }.isFailure)
        assertEquals(2, calls.size)
        assertTrue(calls.all { it.endsWith("/My_pack") })
    }

    @Test fun switchingToLocalStopsTheTransferAndKeepsCompletedItems() {
        val vm = create()
        vm.chooseProvider("https://mock.invalid")
        vm.lookup("My_pack")
        until { !vm.loading && !vm.loadingLibrary }
        val keys = vm.pack!!.items.map { it.item.key }
        vm.download(setOf(keys.first(), keys.last()))
        until { vm.saved.size == 1 && calls.any { "original_3" in it } }
        vm.chooseProvider("")
        hold.countDown()
        until { vm.transfer == null }
        assertNull(vm.pack)
        assertEquals(setOf(keys.first()), vm.saved.keys)
        assertEquals(setOf(keys.first()), StickerStore(app).load().map { it.key }.toSet())
    }
}
