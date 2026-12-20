package io.hydrion.hub.model

import android.content.Context
import io.hydrion.hub.R
import io.hydrion.hub.provider.ModelCatalog
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.provider.externalModelId
import io.hydrion.hub.provider.responsesImageBudget
import io.hydrion.hub.provider.responsesImageLimit
import io.hydrion.hub.provider.route
import io.hydrion.hub.provider.usesDeepSeekDialect
import io.hydrion.hub.stickers.ChatSticker
import io.hydrion.hub.stickers.ChatStickerStore
import io.hydrion.hub.stickers.StickerAccess
import io.hydrion.hub.stickers.StickerNotes
import io.hydrion.hub.stickers.StickerStore
import io.hydrion.hub.stickers.messageSticker
import io.hydrion.hub.stickers.registration
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

internal class StickerSendFailure(message: String, val beforeFirstRequest: Boolean = true) : IllegalStateException(message)

/** Thread identity comes from the accepted send, never from whichever panel is now visible. */
internal class StickerMessenger(private val app: Context, private val book: ChatStickerStore) {
    private fun fail(label: Int): Nothing = throw StickerSendFailure(app.getString(label))

    fun checkInput(access: StickerAccess, user: Message?, model: ProviderModel?, provider: Provider?) {
        if (user?.stickers?.any { item ->
                access.entries.none { it.id == item.stickerId && it.code == item.code }
            } == true) fail(R.string.sticker_unavailable)
        if (access.grants.isEmpty() || model == null || provider == null) return
        if ("image" !in model.profile.input || "text" !in model.profile.input ||
            (provider.usesDeepSeekDialect() && model.externalModelId == "deepseek-v4-pro"))
            fail(R.string.sticker_model_vision)
        if (access.inlineBytes > responsesImageBudget() || access.grants.size > provider.responsesImageLimit)
            fail(R.string.sticker_too_large)
    }

    /** Runs off the main thread, before committing the user prompt or clearing the draft. */
    fun checkDraft(send: PreparedChatSend, catalog: ModelCatalog): Map<String, Long> {
        if (send.before.mode != Mode.Chat || send.reply.imageInvocation != null) {
            if (send.user.stickers.isNotEmpty()) fail(R.string.sticker_chat_only)
            return emptyMap()
        }
        val access = book.access(send.before.id)
        // Never infer a missing selection from today's UUID/code. Only fresh
        // drafts need this proof, not historical prompts or their retries.
        for (item in send.draft.stickers) {
            val selected = item.draftRegistration ?: fail(R.string.sticker_unavailable)
            if (selected != access.registration(item.stickerId, item.code)) fail(R.string.sticker_unavailable)
        }
        val route = send.reply.remoteModel
        val destination = route?.let { catalog.entries(Mode.Chat).find { it.route == route } }
        checkInput(access, send.user, destination?.first, destination?.second)
        return access.grants
    }

    fun turn(request: SessionRequest, expected: Map<String, Long>?): StickerTurn? {
        if (request.chat.mode != Mode.Chat || request.reply.imageInvocation != null) return null
        val local = request.reply.remoteModel == null
        if (local && request.history.lastOrNull()?.stickers.isNullOrEmpty()) return null
        return StickerTurn(app, book, request.chat.id, request.freshSend, expected, ::checkInput)
    }
}

/** Short-lived, per generation. Never installed on translation, title or image requests. */
internal class StickerTurn(
    private val app: Context,
    private val book: ChatStickerStore,
    private val thread: String,
    private val fresh: Boolean,
    private val expected: Map<String, Long>?,
    private val checkInput: (StickerAccess, Message?, ProviderModel?, Provider?) -> Unit,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<StickerTurn>

    private val library = StickerStore(app)
    private var grants: Map<String, Long> = emptyMap()
    private var available: Map<String, ChatSticker> = emptyMap()
    private val resolved = mutableMapOf<String, MessageSticker>()
    private var lastScan = 0
    private var rendered = emptyList<MessageSticker>()

    private fun changed(): Nothing = throw StickerSendFailure(app.getString(R.string.sticker_recheck))

    fun prepare(history: List<Message>, model: ProviderModel? = null, provider: Provider? = null): StickerReplay {
        // An edit creates a new source revision in the same logical user slot.
        // Only that slot in this conversation may carry its existing catalog.
        val anchors = history.filter { it.role == Role.User }.map { it.id }
        val records = if (model == null) emptyMap() else book.stickerEvents(thread, anchors.toSet())
        val included = if (fresh || model == null) null else records.recordedStickerGrants()
        val access = book.access(thread, included)
        if (expected != null && expected != access.grants) changed()
        grants = access.grants
        val latest = history.lastOrNull()?.takeIf { it.role == Role.User && fresh }
        checkInput(access, latest, model, provider)
        if (model == null) {
            // The offline demo can echo an explicitly selected sticker, without
            // claiming that any page has already been shown to a remote model.
            available = access.entries.associateBy { it.code }
            return StickerReplay(emptyMap(), emptyList(), emptyList())
        }
        val pages = if (grants.isEmpty()) emptyList()
            else book.enabledPages(thread, responsesImageBudget() / 4 * 3, included)
        if (pages.associate { it.id to it.grant } != grants) changed()
        val replay = replayStickers(anchors, pages, records, latest != null, StickerNotes(app)::caption)
        available = replay.visible.associateBy { it.code }
        return replay
    }

    fun checkBudget(replay: StickerReplay, attachments: List<Attachment>,
        sources: Map<Attachment, String>, provider: Provider) {
        val images = replay.parts.values.flatMap { parts -> parts.mapNotNull { it.artwork } }
        if (images.isEmpty()) return
        val total = images.sumOf { 22L + (it.size + 2L) / 3 * 4 } +
            attachments.sumOf { sources.getValue(it).length.toLong() }
        if (total > responsesImageBudget() || images.size + attachments.size > provider.responsesImageLimit)
            throw StickerSendFailure(app.getString(R.string.sticker_too_large))
    }

    fun arm(history: List<Message>, replay: StickerReplay, dispatch: ChatDispatch?) {
        if (grants.isEmpty() && replay.parts.isEmpty()) return
        verify()
        if (replay.additions.isNotEmpty()) {
            try {
                book.appendStickerEvents(thread, history.last().id, replay.additions, grants)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                changed()
            }
        }
        if (grants.isNotEmpty()) dispatch?.verifyStickers = ::verify
    }

    private fun verify() {
        val current = if (fresh) book.matchesGrants(thread, grants)
            else grants.isEmpty() || book.isEnabled(thread, grants)
        if (!current) changed()
    }

    /** Resolve only explicitly catalogued codes. No asset lookup based on arbitrary model text.
     * Keep raw message text, tool offsets and stream identities intact for future replays. */
    fun decorate(stream: Flow<Message>): Flow<Message> = stream.map { message ->
        val text = message.text
        if (available.isEmpty() || message.role != Role.Assistant) return@map message
        val scan = !message.status.isActive || text.length < lastScan ||
            (text.length > lastScan && text.indexOf(']', lastScan) >= 0)
        lastScan = text.length
        if (scan) {
            rendered = if ("[sticker:" !in text) emptyList() else withContext(Dispatchers.Default) {
                val codes = stickerCodesIn(text).asSequence().filter(available::containsKey).take(25).distinct().toList()
                if (codes.any { it !in resolved }) withContext(Dispatchers.IO) {
                    for (code in codes) {
                        if (code in resolved) continue
                        val entry = available.getValue(code)
                        try {
                            val item = library.find(entry.key) ?: continue
                            resolved[code] = library.messageSticker(entry, item)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // A concurrently removed or unreadable file leaves a literal marker.
                        }
                    }
                }
                codes.mapNotNull(resolved::get)
            }
        }
        if (rendered.isEmpty()) message else message.copy(stickers = rendered)
    }
}
