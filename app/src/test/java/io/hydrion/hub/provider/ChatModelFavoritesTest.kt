package io.hydrion.hub.provider

import android.app.Application
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.hydrion.hub.MainActivity
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.RemoteModel
import io.hydrion.hub.model.WorkspaceLoad
import io.hydrion.hub.ui.HydrionApp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h880dp-xhdpi")
class ChatModelFavoritesTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()
    private val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }

    @After fun closeWorkspace() { screen.runOnUiThread { owner.viewModelStore.clear() } }

    private fun node(tag: String) = screen.onNodeWithTag(tag)
    private val results get() = node("chat-model-results")

    private fun item(route: RemoteModel, shortcut: Boolean = false, heart: Boolean = false): SemanticsNodeInteraction {
        val prefix = if (shortcut) "chat-model-favorite-option" else "chat-model-option"
        val tag = "$prefix:${route.providerId}/${route.modelId}" + if (heart) ":favorite" else ""
        results.performScrollToNode(hasTestTag(tag))
        return node(tag).assertIsDisplayed()
    }

    private fun readyChat(): HubViewModel {
        val vm = screen.runOnIdle {
            val activity = screen.activity
            // A Robolectric worker can run several Applications. The picker and its fresh reader
            // must both use this Activity's preferences.
            val factory = ViewModelProvider.AndroidViewModelFactory(activity.application)
            val model = ViewModelProvider(owner, factory)[HubViewModel::class.java]
            activity.setContent { CompositionLocalProvider(LocalViewModelStoreOwner provides owner) { HydrionApp() } }
            model
        }
        assertSame(screen.activity.application, vm.getApplication<Application>())
        screen.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.workspaceLoad.value != WorkspaceLoad.Reading
        }
        assertEquals(WorkspaceLoad.Ready, vm.workspaceLoad.value)
        return vm
    }

    @Test fun providerHighlightFollowsTheTappedSectionWhenTwoHeadingsShareTheLastViewport() {
        val vm = readyChat()
        val route = RemoteModel("local", "m0")
        screen.runOnIdle {
            for ((id, count) in listOf("local" to 40, "near" to 1, "last" to 2)) {
                val models = List(count) {
                    ProviderModel("m$it", "$id variant $it",
                        profile = ModelProfile(externalId = if (id == "local") "kept-$it" else "pair-$id-$it"))
                }
                vm.providers.save(Provider(id, Mode.Chat, id, "local", "", models), "", null)
            }
            vm.providers.configure(Mode.Chat, route, emptyMap())
            vm.providers.setChatModelFavorite(RemoteModel("local", "m3"), true)
            vm.setDraft("A synthetic draft")
        }
        node("chat-model-trigger").performClick()
        node("chat-model-select").performClick()
        val bookmark = node("chat-model-bookmark")
        fun chip(id: String) = node("chat-model-provider:$id")
        fun jump(id: String) {
            node("chat-model-providers").performScrollToNode(hasTestTag("chat-model-provider:$id"))
            chip(id).performTouchInput { click(center) }
            node("chat-model-option:$id/m0").assertIsDisplayed()
            chip(id).assertIsSelected()
            bookmark.assertIsNotSelected()
        }
        jump("near")
        jump("last")
        chip("near").assertIsNotSelected()
        jump("near")
        chip("last").assertIsNotSelected()
        results.performScrollToIndex(20)
        chip("local").assertIsSelected()
        results.performScrollToNode(hasTestTag("chat-model-option:last/m1"))
        chip("last").assertIsSelected()

        val query = node("chat-model-search-field")
        query.performTextReplacement("pair-")
        chip("local").assertIsNotEnabled()
        jump("last")
        node("chat-model-option:last/m1").performTouchInput { longClick(center) }
        node("chat-model-config").assertIsDisplayed()
        screen.runOnIdle { screen.activity.onBackPressedDispatcher.onBackPressed() }
        query.assertTextContains("pair-").assertIsNotFocused()
        chip("last").assertIsSelected()
        jump("near")
        bookmark.performTouchInput { click(center) }
        bookmark.assertIsSelected()
        chip("near").assertIsNotSelected()
        screen.runOnIdle { assertEquals(route, vm.state.value.current.modelRoutes?.get(Mode.Chat)) }
    }

    @Test fun bookmarkFromEmptyResultsHighlightsOnceWithoutAffectingManualClear() {
        val vm = readyChat()
        val route = RemoteModel("local", "only")
        val draft = "Keep my draft"
        val catalog = screen.runOnIdle {
            val store = vm.providers
            store.backupCatalog().providers.map { it.id }.forEach { store.remove(it) }
            store.save(Provider("local", Mode.Chat, "Local", "local", "", listOf(ProviderModel("only", "Amber"))), "", null)
            store.setPerChatModel(true)
            store.configure(Mode.Chat, route, emptyMap())
            store.setChatModelFavorite(route, true)
            vm.setDraft(draft)
            store.backupCatalog()
        }
        node("chat-model-trigger").performClick()
        node("chat-model-select").performClick()
        val query = node("chat-model-search-field")
        val bookmark = node("chat-model-bookmark")
        val provider = node("chat-model-provider:local")
        query.performTextReplacement("no-match")
        node("chat-model-search-empty").assertIsDisplayed()
        bookmark.assertIsNotSelected().performTouchInput { click(center) }
        node("chat-model-follow-default").assertIsDisplayed()
        node("chat-model-favorite-option:local/only").assertIsDisplayed().assertIsSelected()
        node("chat-model-option:local/only").assertIsDisplayed().assertIsSelected()
        bookmark.assertIsSelected()
        provider.assertIsNotSelected().performTouchInput { click(center) }
        provider.assertIsSelected()
        bookmark.assertIsNotSelected()
        query.performTextReplacement("am")
        query.performTextClearance()
        node("chat-model-follow-default").assertIsDisplayed()
        bookmark.assertIsNotSelected()
        provider.assertIsNotSelected()
        screen.runOnIdle {
            assertEquals(catalog, vm.providers.backupCatalog())
            assertEquals(route, vm.state.value.current.modelRoutes?.get(Mode.Chat))
            assertEquals(draft, vm.state.value.draft.text)
        }
    }

    @Test fun favoritesFromTheChatPickerSurviveReloadWithoutChoosingOrEditingTheModel() {
        val vm = readyChat()
        val model = ProviderModel("atlas", "Atlas", profile = ModelProfile(externalId = "garden-fixture"))
        val north = Provider("north", Mode.Chat, "North", "local", "", listOf(model))
        val south = north.copy(id = "south", name = "South")
        val first = RemoteModel(north.id, model.id)
        val second = RemoteModel(south.id, model.id)
        screen.runOnIdle {
            vm.providers.save(north, "", null)
            vm.providers.save(south, "", null)
            vm.providers.configure(Mode.Chat, first, emptyMap())
            vm.setDraft("Garden notes")
        }
        val original = screen.runOnIdle { vm.providers.backupCatalog() }
        fun assertSaved(vararg favorites: RemoteModel) {
            screen.runOnIdle {
                val expected = original.copy(favorites = favorites.toSet())
                assertEquals(expected, vm.providers.backupCatalog())
                assertEquals(expected, ProviderStore(screen.activity).backupCatalog())
                assertEquals(first, vm.state.value.current.modelRoutes?.get(Mode.Chat))
                assertEquals("Garden notes", vm.state.value.draft.text)
            }
        }

        node("chat-model-trigger").performClick()
        node("chat-model-select").performClick()
        val query = node("chat-model-search-field")
        query.performTextReplacement("garden-fixture")
        item(second, heart = true).assertIsOff().performTouchInput { click(center) }
        item(second, heart = true).assertIsOn()
        item(first, heart = true).assertIsOff()
        item(first).assertIsSelected()
        item(second).assertIsNotSelected()
        node("chat-model-editor").assertDoesNotExist()
        screen.onNodeWithText("Favorites").assertDoesNotExist()
        assertSaved(second)

        item(first, heart = true).performTouchInput { longClick(center) }
        node("chat-model-editor").assertDoesNotExist()
        assertSaved(first, second)
        query.performTextClearance()
        results.performScrollToIndex(0)
        screen.onNodeWithText("Favorites").assertIsDisplayed()
        item(first, shortcut = true).assert(hasText("Atlas | North"))
        val shortcut = item(second, shortcut = true).assert(hasText("Atlas | South"))
        val beforeEdit = shortcut.fetchSemanticsNode().boundsInRoot.top
        shortcut.performTouchInput { longClick(center) }
        node("chat-model-config").assertIsDisplayed()
        screen.runOnIdle { screen.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(beforeEdit, shortcut.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
        item(second, shortcut = true, heart = true).assertIsOn().performTouchInput { click(center) }
        item(second, heart = true).assertIsOff()
        item(first, heart = true).assertIsOn()
        assertSaved(first)

        item(first, shortcut = true, heart = true).performTouchInput { click(center) }
        results.performScrollToIndex(0)
        screen.onNodeWithText("Favorites").assertDoesNotExist()
        assertSaved()
        item(second).performTouchInput { click(center) }
        node("chat-model-card").assertIsDisplayed()
        screen.runOnIdle { assertEquals(second, vm.state.value.current.modelRoutes?.get(Mode.Chat)) }
    }
}
