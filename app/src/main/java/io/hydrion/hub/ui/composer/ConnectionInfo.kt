package io.hydrion.hub.ui.composer

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.provider.chatProtocol
import io.hydrion.hub.provider.externalModelId
import io.hydrion.hub.provider.route
import io.hydrion.hub.ui.theme.HubStyle

internal enum class LinkState(@StringRes val label: Int, val good: Boolean? = null) {
    Unavailable(R.string.status_unknown), Local(R.string.status_offline), Idle(R.string.status_idle),
    Opening(R.string.status_preparing), Open(R.string.status_connected, true),
    Pending(R.string.status_in_flight), Receiving(R.string.status_receiving, true), Closed(R.string.status_closed, false)
}

internal data class ConnectionInfo(val mode: String, val provider: String, val protocol: String, val state: LinkState)

// Only the in-memory meter can describe a live exchange. A restored timeline, selected model,
// recorded send or previous answer is not by itself evidence of an open socket.
@Composable
internal fun connectionInfo(entry: Pair<ProviderModel, Provider>?, turn: Message?, reading: RequestInput?): ConnectionInfo {
    val none = stringResource(R.string.status_unknown)
    if (entry == null) return ConnectionInfo(none, "—", "—", LinkState.Unavailable)
    val (model, provider) = entry
    val protocol = provider.chatProtocol()
    val image = provider.mode == Mode.Image && provider.protocol.trim().equals("OpenAI Images", true) && provider.id != "demo-image"
    if (protocol == null && !image) {
        if (provider.id != "demo-chat" && provider.id != "demo-image" && !provider.protocol.trim().equals("local", true))
            return ConnectionInfo(none, provider.name, "—", LinkState.Unavailable)
        return ConnectionInfo(stringResource(R.string.status_device), provider.name, "—", LinkState.Local)
    }
    val socket = protocol == ChatProtocol.ResponsesWebSocket
    val input = reading?.takeIf {
        turn?.remoteModel == entry.route && it.model == model.externalModelId &&
            protocol != null && turn.parameters[CHAT_PROTOCOL_PARAMETER] == protocol.name
    }
    val signal = if (socket) input?.socket else null
    val phase = key(signal) { signal?.collectAsStateWithLifecycle()?.value }
    val exchange = input?.timeline?.lastOrNull()?.takeIf {
        turn?.status?.isActive == true && it.number == input.number && it.endedMs == null
    }
    val status = when {
        phase == SocketPhase.Closed -> LinkState.Closed
        phase == SocketPhase.Connecting -> LinkState.Opening
        exchange?.firstBodyMs != null -> LinkState.Receiving
        exchange != null -> LinkState.Pending
        phase == SocketPhase.Connected -> LinkState.Open
        else -> LinkState.Idle
    }
    val api = when (protocol) {
        ChatProtocol.ResponsesHttp, ChatProtocol.ResponsesWebSocket -> "Responses"
        ChatProtocol.ChatCompletionsHttp -> "Chat Completions"
        null -> stringResource(R.string.status_image)
    }
    return ConnectionInfo(if (socket) "WebSocket" else "HTTP", provider.name, api, status)
}

internal val StatusIconSize = 12.dp
internal val StatusLabelGap = 4.dp

@Composable
internal fun WorkspaceLabel(label: String, ready: Boolean?, modifier: Modifier = Modifier, dotHalo: Boolean = true) {
    DockLabel(label, modifier, "workspace-label") {
        StatusIcon("workspace", ready, showDot = ready != null, dotHalo = dotHalo) {
            Icon(painterResource(R.drawable.ic_header_environment), null, Modifier.fillMaxSize())
        }
    }
}

@Composable
internal fun ConnectionLabel(info: ConnectionInfo, caption: String, modifier: Modifier, dotHalo: Boolean = true) {
    DockLabel(caption, modifier, "connection-label") {
        StatusIcon("connection", info.state.good, showDot = true, dotHalo = dotHalo) {
            val color = LocalContentColor.current
            val accent = if (color.luminance() > .18f) Color(0xFF76C9FF) else Color(0xFF0864B6)
            Canvas(Modifier.fillMaxSize()) {
                val unit = size.minDimension / 24f
                fun point(x: Float, y: Float) = Offset(x * unit, y * unit)
                val line = 2.1f * unit
                val a = point(5f, 19f)
                val b = point(19f, 5f)
                val d = point(2.3f, -2.3f)
                drawCircle(color, 3.15f * unit, a, style = Stroke(line))
                drawCircle(color, 3.15f * unit, b, style = Stroke(line))
                if (info.state == LinkState.Opening || info.state == LinkState.Closed) {
                    drawLine(color, a + d, point(9f, 15f), line, StrokeCap.Round)
                    drawLine(color, point(15f, 9f), b - d, line, StrokeCap.Round)
                    if (info.state == LinkState.Closed) {
                        drawLine(color, point(10f, 10f), point(14f, 14f), line, StrokeCap.Round)
                    } else drawCircle(color, 1.1f * unit)
                } else {
                    drawLine(color, a + d, b - d, line, StrokeCap.Round)
                    if (info.state == LinkState.Receiving || info.state == LinkState.Pending) {
                        drawLine(accent, point(6f, 9f), point(10f, 9f), line, StrokeCap.Round)
                        drawLine(accent, point(10f, 9f), point(10f, 13f), line, StrokeCap.Round)
                        drawLine(accent, point(14f, 11f), point(14f, 15f), line, StrokeCap.Round)
                        drawLine(accent, point(14f, 15f), point(18f, 15f), line, StrokeCap.Round)
                    }
                }
            }
        }
    }
}

@Composable
private fun DockLabel(label: String, modifier: Modifier, tag: String, icon: @Composable () -> Unit) {
    Row(modifier.height(with(LocalDensity.current) { 20.sp.toDp().coerceAtLeast(20.dp) }).padding(bottom = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(StatusLabelGap),
        verticalAlignment = Alignment.CenterVertically) {
        icon()
        Text(label, Modifier.weight(1f, fill = false).testTag(tag).wrapContentHeight(unbounded = true),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun StatusIcon(tag: String, good: Boolean?, showDot: Boolean, dotHalo: Boolean, icon: @Composable () -> Unit) {
    val ink = LocalContentColor.current
    Box(Modifier.size(StatusIconSize).testTag("$tag-icon"), contentAlignment = Alignment.Center) {
        icon()
        if (showDot) {
            // Both muted and full-strength foregrounds use the same contrast family.
            val lightInk = ink.luminance() > .18f
            val dot = when (good) {
                true -> if (lightInk) Color(0xFF73C878) else Color(0xFF23652D)
                false -> if (lightInk) Color(0xFFFF7474) else Color(0xFFBA1A1A)
                null -> ink.copy(alpha = .52f)
            }
            val halo = if (dotHalo) {
                val colors = MaterialTheme.colorScheme
                Modifier.background(if (colors.darkChatPanel) HubStyle.DarkChatInset else colors.surfaceContainerHighest, CircleShape)
            } else Modifier
            // Keep identical lower-right placement and pixel rounding with or without the halo.
            Box(Modifier.align(AbsoluteAlignment.BottomRight).absoluteOffset(x = 1.5.dp, y = 1.5.dp)
                .size(6.dp).then(halo).padding(1.dp)) {
                Spacer(Modifier.fillMaxSize().testTag("$tag-status").background(dot, CircleShape))
            }
        }
    }
}

@Composable
internal fun ConnectionDetails(info: ConnectionInfo) {
    @Composable fun detail(@StringRes name: Int, value: String) {
        Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(name), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, Modifier.weight(1.75f), textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontSize = 13.sp, lineHeight = 18.sp)
        }
    }
    detail(R.string.status_current, stringResource(info.state.label))
    detail(R.string.status_api, info.protocol)
    detail(R.string.status_provider, info.provider)
}
