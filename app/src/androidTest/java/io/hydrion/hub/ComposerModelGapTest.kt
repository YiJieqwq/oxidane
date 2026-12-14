package io.hydrion.hub

import android.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.RemoteModel
import io.hydrion.hub.provider.Capability
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.provider.deepSeekProvider
import io.hydrion.hub.ui.HydrionApp
import java.util.UUID
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ComposerModelGapTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    private fun node(tag: String) = screen.onNodeWithTag(tag, useUnmergedTree = true)

    private fun checkInk(direction: LayoutDirection, model: ProviderModel, enabled: Boolean): Rect {
        val capsule = node("composer-capsule")
        val viewport = capsule.fetchSemanticsNode()
        val density = viewport.layoutInfo.density.density
        val bitmap = capsule.captureToImage().asAndroidBitmap()
        fun box(node: SemanticsNodeInteraction) = node.fetchSemanticsNode().boundsInRoot
            .translate(-viewport.boundsInRoot.left, -viewport.boundsInRoot.top)

        // The control bounds locate each crop. Only pixels belonging to its ink count as the visible edge.
        fun ink(node: SemanticsNodeInteraction, accepts: (Int) -> Boolean): IntRange {
            val region = box(node)
            val cols = (region.left.roundToInt() until region.right.roundToInt()).filter { x ->
                (region.top.roundToInt() until region.bottom.roundToInt()).any { y -> accepts(bitmap.getPixel(x, y)) }
            }
            assertTrue("No ink at $region", cols.isNotEmpty())
            return cols.first()..cols.last()
        }
        val labelTag = hasTestTag("chat-model-source-label")
        val name = screen.onNode(hasText(model.name) and hasAnyAncestor(labelTag), useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        name.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals("Fixture must exercise actual text truncation", model.id == "long", layouts.single().isLineEllipsized(0))
        // The chat palette uses #EDEDED instead of pure white. Check the actual
        // configured ink and still require a bright, opaque core in the text crop.
        val nameInk = layouts.single().layoutInput.style.color.toArgb()
        val lightest = minOf(Color.red(nameInk), Color.green(nameInk), Color.blue(nameInk))
        assertTrue(lightest >= 235)
        ink(name) { minOf(Color.red(it), Color.green(it), Color.blue(it)) >= lightest - 2 }
        val label = box(node("chat-model-source-label"))
        val mic = box(node("chat-composer-dictate").assertIsEnabled().assertHasClickAction())
        val send = box(node("chat-composer-send"))
        val tolerance = 1.5f
        val rtl = direction == LayoutDirection.Rtl
        val geometry = "direction=$direction model=${model.id} enabled=$enabled " +
            "capsule=${viewport.boundsInRoot} label=$label mic=$mic send=$send " +
            "ellipsis=${layouts.single().isLineEllipsized(0)}"
        assertTrue("Model label stays outside the dictation target: $geometry", if (rtl) label.left >= mic.right - tolerance
            else label.right <= mic.left + tolerance)
        assertTrue("Dictation and send have separate targets: $geometry", if (rtl) send.right <= mic.left + tolerance
            else mic.right <= send.left + tolerance)
        assertTrue("Dictation retains its 48dp target", mic.width >= 48f * density - tolerance &&
            mic.height >= 48f * density - tolerance)

        val face = node("chat-composer-action-face")
        val disk = box(face)
        val paint = bitmap.getPixel(disk.center.x.roundToInt(), (disk.top + disk.height * .16f).roundToInt())
        assertTrue("Disk differs from composer at its corner", paint != bitmap.getPixel(disk.left.roundToInt(), disk.top.roundToInt()))
        assertEquals("Active or muted blue", if (enabled) 0xFF2B67C5.toInt() else 0xFF234170.toInt(), paint)
        val paintedDisk = ink(face) { it == paint }
        assertEquals("Dark chat send face", 30f * density, disk.width, 1f)
        assertEquals("Solid fill must span the send circle", disk.width, paintedDisk.count().toFloat(), 2f)

        val trailingClearance = if (rtl) disk.left else bitmap.width - disk.right
        assertEquals("Send centre stays at its original trailing inset", 26f * density,
            trailingClearance + disk.width / 2, tolerance)
        val microphoneToSend = (disk.center.x - mic.center.x) * (if (rtl) -1f else 1f)
        assertEquals("The mic sits immediately before the unchanged send face", 48f * density, microphoneToSend, 2f)
        assertEquals("Microphone and send share the toolbar center line", disk.center.y, mic.center.y, tolerance)
        return face.fetchSemanticsNode().boundsInRoot
    }

    @Test fun modelInkKeepsTheToolbarRhythmInBothDirections() {
        val vm = screen.runOnIdle { ViewModelProvider(screen.activity)[HubViewModel::class.java] }
        val before = vm.providers.catalog.value
        val originalDraft = vm.state.value.draft.text
        val models = listOf(ProviderModel("short", "Max"), ProviderModel("long", "Atlas Model ".repeat(20) + "Max",
            listOf(Capability("effort", "Effort", listOf("Low", "High")))))
        val provider = deepSeekProvider.copy(id = "gap-test-${UUID.randomUUID()}", models = models)
        val dir = mutableStateOf(LayoutDirection.Ltr)
        try {
            screen.runOnUiThread { screen.activity.setContent {
                CompositionLocalProvider(LocalLayoutDirection provides dir.value) {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.widthIn(max = 320.dp)) { HydrionApp() }
                    }
                }
            } }
            screen.runOnIdle { vm.providers.save(provider, "", null) }
            for (direction in LayoutDirection.values()) for (model in models) {
                screen.runOnIdle {
                    dir.value = direction
                    val parameters = if (model.id == "long") mapOf("effort" to "High") else emptyMap()
                    vm.providers.configure(Mode.Chat, RemoteModel(provider.id, model.id), parameters)
                    vm.setDraft("1")
                }
                val enabledDisk = checkInk(direction, model, enabled = true)
                node("chat-model-trigger").performClick()
                node("chat-model-card").assertIsDisplayed()
                screen.runOnIdle { vm.setDraft(" ") }
                node("effort-dismiss").performClick()
                node("chat-model-card").assertDoesNotExist()
                assertEquals("Exiting the HUD and changing readiness preserve the send circle",
                    enabledDisk, checkInk(direction, model, enabled = false))
            }
        } finally {
            screen.runOnIdle {
                // An unpinned chat follows its default. Drop the fixture pin before removing its provider.
                before.active[Mode.Chat]?.let { vm.providers.configure(Mode.Chat, it, before.overrides[it].orEmpty()) }
                    ?: vm.providers.followChatDefault()
                vm.providers.remove(provider.id)
                vm.setDraft(originalDraft)
                assertEquals(before.active[Mode.Chat], vm.providers.catalog.value.active[Mode.Chat])
            }
        }
    }
}
