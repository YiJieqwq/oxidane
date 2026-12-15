package io.hydrion.hub.ui.sidebar

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.res.stringResource
import io.hydrion.hub.R
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.hydrion.hub.model.Mode
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageTone

@Composable
internal fun WorkspaceDrawer(
    mode: Mode, drawer: DrawerState, onClose: () -> Unit, workspaceCovered: Boolean = false,
    gesturesEnabled: Boolean = true, modifier: Modifier = Modifier,
    drawerContent: @Composable (width: Dp, visible: Boolean) -> Unit,
    content: @Composable () -> Unit
) {
    val chat = mode == Mode.Chat
    BoxWithConstraints(modifier.fillMaxSize().clipToBounds()) {
        val width = if (chat) minOf(maxWidth * 0.80f, 348.dp)
            else (LocalConfiguration.current.screenWidthDp.dp - 44.dp).coerceIn(220.dp, 348.dp)
        val widthPx = with(LocalDensity.current) { width.roundToPx() }
        val visible by remember(drawer, widthPx) { derivedStateOf {
            drawer.isOpen || drawer.targetValue == DrawerValue.Open || drawer.currentOffset > -widthPx + 1f
        } }
        ModalNavigationDrawer(drawerState = drawer, gesturesEnabled = gesturesEnabled,
            drawerContent = {
                val edge = if (chat && LocalMessageStyle.current.tone == MessageTone.Dark) Modifier.drawWithContent {
                    drawContent()
                    // Two physical pixels inside the moving sheet, on the side facing the chat.
                    val stroke = minOf(2f, size.width)
                    val x = if (layoutDirection == LayoutDirection.Ltr) size.width - stroke else 0f
                    drawRect(Color(0xFF424242), Offset(x, 0f), Size(stroke, size.height))
                } else Modifier
                // Material requests drawer focus at the open anchor. In touch mode land on the
                // pane itself; entering an editable search field would start another IME session.
                val inputMode = LocalInputModeManager.current
                val touchLanding = if (chat && visible) Modifier.focusProperties {
                    if (inputMode.inputMode == InputMode.Touch) canFocus = true
                } else Modifier
                DrawerPane(disabled = chat && !visible, modifier = edge.then(touchLanding)) { drawerContent(width, visible) }
            },
        ) {
            Box(Modifier.fillMaxSize().testTag("drawer-workspace")) {
                val opening = drawer.targetValue == DrawerValue.Open
                DrawerPane(disabled = chat && (drawer.isOpen || opening || workspaceCovered),
                    modifier = Modifier.fillMaxSize(), content = content)
                if (chat && opening && !drawer.isOpen) {
                    // Material's dismiss action takes over when the open anchor is reached.
                    val closeLabel = stringResource(R.string.drawer_dismiss)
                    Box(Modifier.matchParentSize().clickable(
                        interactionSource = null, indication = null, role = Role.Button, onClick = onClose
                    ).semantics { contentDescription = closeLabel })
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DrawerPane(disabled: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val focus = LocalFocusManager.current
    var hasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(disabled, hasFocus) {
        if (disabled && hasFocus) focus.clearFocus()
    }
    val barrier = if (disabled) Modifier.clearAndSetSemantics { }.focusProperties {
        enter = { FocusRequester.Cancel }
    } else Modifier
    Box(modifier.onFocusChanged { hasFocus = it.hasFocus }.then(barrier).focusGroup()) { content() }
}
