package io.hydrion.hub.ui.composer

import android.os.Looper
import android.content.Context
import android.content.res.Configuration
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.TextStyle
import androidx.lifecycle.ViewModelProvider
import io.hydrion.hub.ui.assertChatTextStyle
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.model.AppRestoreStore
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.WorkspaceLoad
import io.hydrion.hub.model.RemoteModel
import io.hydrion.hub.provider.Capability
import io.hydrion.hub.provider.ChatTriggerLabel
import io.hydrion.hub.provider.ChatTriggerText
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.provider.deepSeekProvider
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageStyle
import io.hydrion.hub.ui.messages.MessageStyleStore
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// Robolectric can reuse a process for Applications with different preference directories.
// Let MainActivity acquire its store from this test's Application, then restore the prior process.
internal class IsolatedMessageStyles : ExternalResource() {
    private val instance = MessageStyleStore::class.java.getDeclaredField("instance").apply { isAccessible = true }
    private var previous: MessageStyleStore? = null
    override fun before() {
        previous = instance.get(null) as MessageStyleStore?
        instance.set(null, null)
    }
    override fun after() { instance.set(null, previous) }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h880dp-xhdpi")
class ComposerEffortColorTest {
    private val screen = createAndroidComposeRule<MainActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(IsolatedMessageStyles()).around(screen)
    private val levels = listOf("Default", "Low", "High")
    private val peak = Color(0xFF924FF7)
    private val gray = Color(0xFFAFAFAF)
    private fun tag(id: String) = screen.onNodeWithTag(id, useUnmergedTree = true)
    private fun source(text: String) = screen.onNode(hasText(text) and hasAnyAncestor(hasTestTag("chat-model-source-label")), useUnmergedTree = true)

    private fun SemanticsNodeInteraction.style(): TextStyle {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single().layoutInput.style
    }

    private data class RowSample(val model: TextStyle, val suffix: TextStyle, val bounds: Rect, val pickerInk: Color)

    private fun checkLevels(expected: List<Color>): List<RowSample> = levels.mapIndexed { index, level ->
        tag("chat-model-trigger").performClick()
        tag("chat-model-effort").performSemanticsAction(SemanticsActions.SetProgress) { it(index.toFloat()) }
        val title = tag("chat-model-effort-title").assertTextEquals(level)
        val pickerInk = title.style().color
        if (level == "High") assertEquals(peak, pickerInk)
        tag("effort-dismiss").performClick()
        val suffix = source(level).assertIsDisplayed()
        val style = suffix.style()
        assertEquals(level, expected[index], style.color)
        val modelStyle = source("Atlas").style()
        assertEquals("Effort highlighting never tints the model name", Color.White, modelStyle.color)
        assertEquals(14.sp, modelStyle.fontSize)
        assertEquals(FontWeight.Medium, modelStyle.fontWeight)
        assertEquals(modelStyle.fontSize, style.fontSize)
        assertEquals(FontWeight.Medium, style.fontWeight)
        RowSample(modelStyle, style.copy(color = Color.Unspecified), suffix.fetchSemanticsNode().boundsInRoot, pickerInk)
    }

    private fun toggleInAppearance(enable: Boolean) {
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_sidebar)).performClick()
        screen.onNodeWithTag("drawer-settings").performClick()
        screen.onNodeWithText(screen.activity.getString(R.string.settings_style)).performScrollTo().performClick()
        val setting = screen.onNode(isToggleable() and hasText("Color-code reasoning effort levels")).performScrollTo()
        if (enable) setting.assertIsOff().performClick().assertIsOn() else setting.assertIsOn().performClick().assertIsOff()
        val app = screen.activity.applicationContext
        val name = AppRestoreStore.current(app).preference("message_style")
        assertEquals(enable.toString(), app.getSharedPreferences(name, Context.MODE_PRIVATE)
            .getString("colorCodeReasoningEffort", null))
        assertEquals(enable, MessageStyleStore(app).style.value.colorCodeReasoningEffort)
        repeat(2) { screen.onNodeWithContentDescription(screen.activity.getString(R.string.settings_back)).performClick() }
    }

    @Test fun headerFinishCanBeSwitchedInAppearanceWithoutChangingTheDraftOrLayout() {
        val vm = screen.runOnIdle { ViewModelProvider(screen.activity)[HubViewModel::class.java] }
        screen.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.workspaceLoad.value == WorkspaceLoad.Ready
        }
        screen.runOnIdle { vm.setDraft("Garden notes") }
        val bounds = tag("header-identity").fetchSemanticsNode().boundsInRoot
        val editor = tag("composer-capsule").fetchSemanticsNode().boundsInRoot
        for (glass in listOf(false, true)) {
            screen.onNodeWithContentDescription(screen.activity.getString(R.string.header_sidebar)).performClick()
            screen.onNodeWithTag("drawer-settings").performClick()
            screen.onNodeWithText(screen.activity.getString(R.string.settings_style)).performScrollTo().performClick()
            val label = if (glass) R.string.header_glass else R.string.header_gray
            screen.onNodeWithText(screen.activity.getString(label)).performScrollTo().performClick().assertIsSelected()
            assertEquals(glass, MessageStyleStore(screen.activity).style.value.blueGlassHeader)
            repeat(2) { screen.onNodeWithContentDescription(screen.activity.getString(R.string.settings_back)).performClick() }
            assertEquals("Garden notes", vm.state.value.draft.text)
            assertEquals(bounds, tag("header-identity").fetchSemanticsNode().boundsInRoot)
            assertEquals(editor, tag("composer-capsule").fetchSemanticsNode().boundsInRoot)
        }
    }

    @Test fun appearanceSwitchUpdatesTheComposerAndPersistsBothChoices() {
        val chinese = Configuration(screen.activity.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
        assertEquals("推理档位异色", screen.activity.createConfigurationContext(chinese).getString(R.string.settings_color_code_reasoning_effort))
        val model = ProviderModel("effort-fixture", "Atlas", listOf(Capability("effort", "Effort", levels)))
        val provider = deepSeekProvider.copy(id = "effort-color-fixture", models = listOf(model))
        val vm = screen.runOnIdle { ViewModelProvider(screen.activity)[HubViewModel::class.java] }
        screen.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.workspaceLoad.value == WorkspaceLoad.Ready
        }
        screen.runOnIdle {
            vm.providers.save(provider, "", null)
            vm.providers.configure(Mode.Chat, RemoteModel(provider.id, model.id), emptyMap())
            vm.setDraft("Garden notes")
        }
        val white = List(levels.size) { Color.White }
        val original = checkLevels(white)
        toggleInAppearance(true)
        assertEquals(original, checkLevels(listOf(gray, gray, Color(0xFFC7C4D9))))
        toggleInAppearance(false)
        assertEquals(original, checkLevels(white))
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h800dp-xhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun longModelReservesTheEffortAndThePanelSearchUsesTheComposerSize() {
        val name = "Lantern Vision Research 模型 Extended Context"
        val model = ProviderModel("long-label", name, listOf(Capability("effort", "Effort", levels)))
        val provider = deepSeekProvider.copy(id = "compact-label-fixture", models = listOf(model))
        val vm = screen.runOnIdle { ViewModelProvider(screen.activity)[HubViewModel::class.java] }
        screen.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.workspaceLoad.value == WorkspaceLoad.Ready
        }
        screen.runOnIdle {
            vm.providers.save(provider, "", null)
            vm.providers.configure(Mode.Chat, RemoteModel(provider.id, model.id), mapOf("effort" to "High"))
            vm.setDraft("A draft")
        }
        assertEquals("A draft", screen.runOnIdle { vm.state.value.draft.text })
        val title = source(name).assertIsDisplayed()
        val effort = source("High").assertIsDisplayed()
        fun layout(node: SemanticsNodeInteraction): TextLayoutResult {
            val layouts = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            return layouts.single()
        }
        assertEquals(1, layout(effort).lineCount)
        assertTrue("Long model must ellipsize within its allocated width: ${layout(title).size}", layout(title).isLineEllipsized(0))
        println("Parked model row at 320dp: model=${layout(title).size}, effort=${layout(effort).size}, " +
            "effort ellipsis=${layout(effort).isLineEllipsized(0)}, trigger=${tag("chat-model-trigger").fetchSemanticsNode().boundsInRoot}")
        val titleBounds = title.fetchSemanticsNode().boundsInRoot
        val effortBounds = effort.fetchSemanticsNode().boundsInRoot
        val trigger = tag("chat-model-trigger")
        val area = trigger.fetchSemanticsNode().boundsInRoot
        assertTrue(area.left <= titleBounds.left && titleBounds.right <= effortBounds.left && effortBounds.right <= area.right)
        trigger.performClick()
        tag("chat-model-select").performClick()
        val hint = screen.activity.getString(R.string.chat_panel_model_search_hint)
        assertChatTextStyle(screen.onNode(hasText(hint) and hasAnyAncestor(hasTestTag("chat-model-search-field")), useUnmergedTree = true).style())
        val field = tag("chat-model-search-field").performClick()
        field.performTextReplacement("Lantern")
        assertChatTextStyle(field.style())
    }

    @Test fun lightComposerRestoresItsOriginalSecondaryInkWhenEnabled() {
        val enabled = mutableStateOf(false)
        val glass = mutableStateOf(true)
        val scheme = lightColorScheme()
        screen.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                MaterialTheme(colorScheme = scheme) {
                    CompositionLocalProvider(LocalMessageStyle provides MessageStyle(colorCodeReasoningEffort = enabled.value, blueGlassHeader = glass.value)) {
                        ChatTriggerText(ChatTriggerLabel("Atlas", "Default"), dark = false,
                            style = MaterialTheme.typography.labelLarge, gapPx = 4, modifier = Modifier)
                    }
                }
            }
        }
        val suffix = screen.onNodeWithText("Default")
        val name = screen.onNodeWithText("Atlas")
        assertEquals(scheme.onSurface, suffix.style().color)
        assertEquals(scheme.onSurface, name.style().color)
        screen.runOnIdle { enabled.value = true }
        assertEquals(scheme.onSurfaceVariant, suffix.style().color)
        assertEquals(scheme.onSurface, name.style().color)
        screen.runOnIdle { glass.value = false }
        assertEquals(scheme.onSurfaceVariant, suffix.style().color)
        screen.runOnIdle { enabled.value = false }
        assertEquals(scheme.onSurface, suffix.style().color)
        screen.runOnIdle { glass.value = true }
        assertEquals(scheme.onSurface, suffix.style().color)
    }
}
