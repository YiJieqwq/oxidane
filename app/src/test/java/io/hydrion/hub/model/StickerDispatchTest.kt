package io.hydrion.hub.model

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import io.hydrion.hub.R
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.ModelProfile
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.stickers.LocalAtlas
import io.hydrion.hub.stickers.StickerStore
import io.hydrion.hub.stickers.atlasLabels
import io.hydrion.hub.stickers.draftSticker
import io.hydrion.hub.timeline.PlainChatFixture
import io.hydrion.hub.timeline.PlainChatTimeline
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

/** Uses the same editor and thread scope as a real send, but only a generated color swatch. */
internal fun HubViewModel.grantSampleSticker(): Pair<String, MessageSticker> {
    val thread = state.value.current.id
    val store = StickerStore(getApplication<Application>())
    val image = Bitmap.createBitmap(1024, 1024, Bitmap.Config.ARGB_8888)
    try {
        image.eraseColor(0xff347289.toInt())
        val bytes = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val item = store.importImage(bytes)
        chatStickers.add(thread, item)
        val entries = chatStickers.list(thread)
        val atlas = LocalAtlas.encode(image, atlasLabels(entries, mapOf(item.key to item)))
        val id = chatStickers.appendPages(thread, entries, sequenceOf(atlas), enable = true).single()
        val access = chatStickers.access(thread)
        return id to store.draftSticker(access, access.entries.single(), item)
    } finally {
        image.recycle()
    }
}

@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-night-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class StickerDispatchTest : PlainChatFixture() {
    @After fun close() = screen.runOnIdle { owner.viewModelStore.clear() }

    private fun waitFor(done: () -> Boolean) = screen.waitUntil(15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        done()
    }

    private fun start(transport: ResponsesTransport, images: Boolean = true, legacy: Boolean = false): HubViewModel {
        val app = isolatedApp()
        val pilot = if (legacy) PlainChatTimeline(app.filesDir.resolve("pilot").apply { mkdir() }) { throw it } else null
        val vm = attach(app, pilot, transport)
        val model = ProviderModel("fixture", "Fixture",
            profile = ModelProfile(input = if (images) setOf("image", "text") else setOf("text")))
        screen.runOnIdle {
            vm.providers.save(Provider("fixture", Mode.Chat, "Test", ChatProtocol.ResponsesHttp.label,
                "https://example.invalid/v1", listOf(model)), "synthetic", model.id)
            vm.setDraft("still here")
        }
        return vm
    }

    @Test fun revokingDuringTheHandshakeWritesNothingAndRestoresTheWholeDraft() {
        val output = ByteArrayOutputStream()
        lateinit var vm: HubViewModel
        lateinit var id: String
        lateinit var sheet: String
        val reads = AtomicInteger()
        val transport = ResponsesTransport { url ->
            object : HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream(): ByteArrayOutputStream {
                    reads.incrementAndGet()
                    vm.chatStickers.setEnabled(id, sheet, false)
                    return output
                }
            }
        }
        vm = start(transport)
        id = vm.state.value.current.id
        val choice = vm.grantSampleSticker()
        sheet = choice.first
        screen.runOnIdle { vm.addSticker(choice.second) }
        val draft = vm.state.value.draft
        screen.onNodeWithContentDescription("发送消息").performClick()
        waitFor { reads.get() > 0 && !vm.state.value.isGenerating && vm.errors.value[id] != null }
        assertEquals(1, reads.get())
        assertEquals(0, output.size())
        assertEquals(screen.activity.getString(R.string.sticker_recheck), vm.errors.value[id])
        assertEquals(draft, vm.state.value.draft)
        waitFor { vm.threadStore!!.database(id).use { it.readChat(id).second == draft } }
    }

    @Test fun staleStickerDoesNotConsumeTheDraftOrCreateAPrompt() = rejectBeforeSubmit(vision = true)
    @Test fun evenTextOnlyPromptsNeedVisionWhenThereIsAPendingPage() = rejectBeforeSubmit(vision = false)

    @Test fun reEnablingDoesNotReactivateADraft() = rejectBeforeSubmit(vision = true, reEnable = true)
    @Test fun fileEditorAlsoRejectsReEnabledDrafts() = rejectBeforeSubmit(vision = true, reEnable = true, legacy = true)

    private fun rejectBeforeSubmit(vision: Boolean, reEnable: Boolean = false, legacy: Boolean = false) {
        val calls = AtomicInteger()
        val vm = start(ResponsesTransport { calls.incrementAndGet(); error("No network expected") }, images = vision, legacy = legacy)
        val id = vm.state.value.current.id
        val (sheet, item) = vm.grantSampleSticker()
        if (vision) {
            screen.runOnIdle { vm.addSticker(item) }
            vm.chatStickers.setEnabled(id, sheet, false)
            if (reEnable) vm.chatStickers.setEnabled(id, sheet, true)
        }
        val prior = vm.state.value
        val warning = screen.runOnIdle {
            vm.viewModelScope.async(start = CoroutineStart.UNDISPATCHED) { vm.notice.first { it != null } }
        }
        screen.onNodeWithContentDescription("发送消息").performClick()
        waitFor { warning.isCompleted || calls.get() > 0 }
        assertEquals(0, calls.get())
        val label = if (vision) R.string.sticker_unavailable else R.string.sticker_model_vision
        assertEquals(screen.activity.getString(label), runBlocking { warning.await() })
        assertEquals(prior.draft, vm.state.value.draft)
        assertEquals(prior.current.messages, vm.state.value.current.messages)
    }
}
