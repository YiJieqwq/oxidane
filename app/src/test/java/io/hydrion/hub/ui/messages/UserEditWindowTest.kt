package io.hydrion.hub.ui.messages

import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Role
import io.hydrion.hub.ui.theme.HydrionTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w400dp-h869dp-night-xhdpi", shadows = [HeadlessMagnifier::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UserEditWindowTest {
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    private fun open(scale: Float = 1f) {
        val msg = Message(role = Role.User, text = "Heading to the lighthouse")
        screen.runOnIdle { screen.activity.findViewById<ViewGroup>(android.R.id.content).removeAllViews() }
        screen.setContent {
            HydrionTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                    UserMessageEditor(
                        original = msg, input = TextFieldValue("Updated question"), change = {},
                        valid = true, preparing = false, dismiss = {}, save = {}, resend = {},
                        resendModel = "Hydrion", routeProblem = null, allowBranch = true, branchModel = "Hydrion",
                        imageModel = null, branchProblem = null, branchAvailable = true, branch = {}
                    )
                }
            }
        }
        screen.waitForIdle()
    }

    private fun bar(leftPx: Int) {
        screen.runOnUiThread {
            val view = requireNotNull(ShadowDialog.getLatestDialog()?.window).findViewById<View>(android.R.id.content)
            val system = WindowInsetsCompat.Type.navigationBars()
            val insets = WindowInsetsCompat.Builder(ViewCompat.getRootWindowInsets(view) ?: WindowInsetsCompat.CONSUMED)
                .setInsets(system, Insets.of(leftPx, 0, 0, 0)).setVisible(system, leftPx != 0).build()
            ViewCompat.dispatchApplyWindowInsets(view, insets)
        }
        screen.waitForIdle()
    }

    private fun checkPlacement(stacked: Boolean) {
        val label = screen.activity.getString(R.string.turn_save_send_model, "Hydrion")
        val model = screen.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val branch = screen.onNodeWithTag("user-edit-branch", true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val send = screen.onNodeWithText(screen.activity.getString(R.string.turn_save_send))
            .assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().boundsInRoot
        assertTrue("actions overlap", branch.right <= send.left)
        assertTrue("model=$model branch=$branch send=$send stacked=$stacked", if (stacked) {
            model.bottom <= minOf(branch.top, send.top)
        } else {
            model.left >= branch.right && model.right <= send.left && model.center.y in branch.top..branch.bottom
        })
        screen.onNodeWithTag("user-edit-field", true).assertIsFocused().assertTextContains("Updated question")
    }

    @Test fun movingSideBarUsesSafeWidthWithoutLosingFocus() {
        open()
        bar(0)
        checkPlacement(false)
        // The window reports 400 dp throughout, but the system bar leaves only 352 dp.
        bar(96)
        checkPlacement(true)
        bar(0)
        checkPlacement(false)
    }

    @Test fun largeTextHasASeparateModelLineEvenOnTheFullWindow() {
        open(1.3f)
        checkPlacement(true)
    }
}
