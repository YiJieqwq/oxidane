package io.hydrion.hub.model

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/** A conflated write always carries the last full snapshot plus all progress since that snapshot. */
internal data class HistoryWrite(val order: Long, val baseId: String, val base: SavedWorkspace,
    val replies: Map<String, Message> = emptyMap(), val baseOrder: Long = order,
    val terminals: HistoryTerminals? = null)

private val historyOrder = AtomicLong()
internal fun nextHistoryOrder(): Long = historyOrder.incrementAndGet()

/** A checkpoint carries the terminal evidence of its full base. A later full save includes any
 * uncommitted observations as well, even when the selected revision or thread has since changed. */
internal class HistoryTerminals {
    private val pending = linkedMapOf<ChatTerminal, Long>()
    @Synchronized fun record(end: ChatTerminal) { pending.putIfAbsent(end, nextHistoryOrder()) }
    @Synchronized fun through(baseOrder: Long) = pending.entries.takeWhile { it.value <= baseOrder }.map { it.key }
    @Synchronized fun committed(baseOrder: Long) { pending.entries.removeAll { it.value <= baseOrder } }
}

/** Owned by the session's main scope. A new base invalidates every previous overlay, including retries
 * that reuse a reply ID. Queuing a checkpoint does not traverse history or encode it on the UI thread. */
internal class HistoryChanges {
    var latest: HistoryWrite? = null
        private set
    private val terminals = HistoryTerminals()
    fun recordTerminal(end: ChatTerminal) = terminals.record(end)

    // A proposed send is private to its transaction until SQLite accepts it.
    fun proposal(saved: SavedWorkspace) = HistoryWrite(nextHistoryOrder(), newId(), saved, terminals = terminals)
    fun full(saved: SavedWorkspace): HistoryWrite = proposal(saved).also { latest = it }

    fun checkpoint(chat: String, reply: Message): HistoryWrite? {
        val base = latest ?: return null
        return base.copy(order = nextHistoryOrder(), replies = base.replies + (chat to reply)).also { latest = it }
    }
}

/** Both files are local. The base's on-disk nonce makes an interrupted two-file replacement safe. */
internal class HistoryFile(context: Context) {
    val path = AppRestoreStore.current(context).history(context.filesDir)
    private val file = AtomicFile(path)
    private val progress = AtomicFile(File(path.parentFile, path.name + ".active"))
    private class Publication {
        var baseOrder = 0L
        var committed = 0L
        var newest = 0L
    }
    private companion object { val publications = mutableMapOf<File, Publication>() }
    private val publication = synchronized(publications) { publications.getOrPut(path.absoluteFile) { Publication() } }

    fun load(): SavedWorkspace = synchronized(publication) {
        val json = try {
            file.openRead().bufferedReader().use { JSONObject(it.readText()) }
        } catch (missing: FileNotFoundException) {
            if (Files.notExists(path.toPath())) return SavedWorkspace()
            throw missing
        }
        val saved = decodeWorkspace(json)
        val baseId = json.optional("checkpointBase") ?: return saved
        val overlay = try {
            progress.openRead().bufferedReader().use { JSONObject(it.readText()) }
        } catch (missing: FileNotFoundException) {
            if (Files.notExists(progress.baseFile.toPath())) return saved
            throw missing
        }
        if (overlay.optional("base") != baseId) return saved
        val replies = overlay.getJSONObject("replies")
        return saved.copy(history = saved.history.map { chat ->
            val data = replies.optJSONObject(chat.id) ?: return@map chat
            val index = chat.messages.indexOfFirst { it.id == data.optString("id") && it.status.isActive }
            if (index < 0) return@map chat
            val reply = readMessage(data)
            require(reply.status.isActive && reply.role == Role.Assistant)
            chat.copy(messages = chat.messages.toMutableList().apply { set(index, reply) })
        })
    }

    /** Keep the base and its accepted active overlay fixed while checking a migration candidate. */
    fun <T> withCommittedSnapshot(block: (SavedWorkspace) -> T): T =
        synchronized(publication) { block(load()) }

    fun save(saved: SavedWorkspace) = synchronized(publication) {
        atomicWrite(file, encodeWorkspace(saved))
        publication.baseOrder = nextHistoryOrder()
        publication.committed = publication.baseOrder
        progress.delete()
    }

    // Serialized with backup publication by the caller. A failed write can be retried at the
    // same order. Older active work can never rewrite a later terminal commit.
    fun write(batch: HistoryWrite): Boolean = synchronized(publication) {
        if (batch.baseOrder < publication.baseOrder) return false
        if (batch.order <= publication.committed) return true
        if (batch.order < publication.newest) return false
        publication.newest = batch.order
        if (publication.baseOrder != batch.baseOrder) {
            val active = batch.base.history.any { chat -> chat.messages.any { it.status.isActive } }
            atomicWrite(file, encodeWorkspace(batch.base).put("checkpointBase", batch.baseId.takeIf { active }))
            publication.baseOrder = batch.baseOrder
        }
        if (batch.replies.isEmpty()) progress.delete() else {
            val rows = JSONObject()
            batch.replies.forEach { (chat, row) -> rows.put(chat, writeMessage(row)) }
            atomicWrite(progress, JSONObject().put("base", batch.baseId).put("replies", rows))
        }
        publication.committed = batch.order
        return true
    }

    private fun atomicWrite(target: AtomicFile, json: JSONObject) {
        val destination = target.baseFile
        val staged = File(destination.parentFile, destination.name + ".pending")
        try {
            staged.writeSynced(json.toString().toByteArray(Charsets.UTF_8))
            publishBackupFile(staged, destination)
        } finally {
            staged.delete()
        }
    }
}

private fun readParameters(fields: JSONObject) = fields.keys().asSequence().associateWith(fields::getString)

internal fun decodeWorkspace(json: JSONObject, parameters: (JSONObject) -> Map<String, String> = ::readParameters): SavedWorkspace {
    fun readPending(item: JSONObject) = readConversation(item, parameters).also { require(!it.archived) }
    val history = json.optJSONArray("history").objects().map { readConversation(it, parameters) }
    val drafts = json.optJSONObject("drafts") ?: JSONObject()
    val assistants = json.optJSONArray("assistants").objects().map {
        LocalAssistant(it.getString("id"), it.getString("name"), it.optional("sidebarGroup")?.takeIf(LocalAssistant::validName),
            it.optional("systemPrompt").orEmpty().takeIf(LocalAssistant::validPrompt).orEmpty(), it.readRoute("chatModel"),
            it.optional("avatarText").orEmpty().takeIf(LocalAssistant::validAvatar).orEmpty(),
            it.optInt("contextLimit").takeIf { count -> count in LocalAssistant.ContextLimits },
            it.optJSONArray("manualPanelTools")?.let { tools ->
                val names = (0 until tools.length()).mapTo(mutableSetOf(), tools::optString)
                ManualPanelTool.entries.filterTo(mutableSetOf()) { tool -> tool.name in names }
            }.orEmpty())
    }.ifEmpty { listOf(LocalAssistant.Default) }
    val lastThreads = json.optJSONObject("lastThreads") ?: JSONObject()
    val defaults = Draft()
    return SavedWorkspace(history, drafts.keys().asSequence().associateWith { id ->
        val draft = drafts.getJSONObject(id)
        val imageTool = draft.optString("imageTool", defaults.imageTool)
        Draft(draft.optString("text"), readAttachments(draft.optJSONArray("attachments")),
            draft.optString("search", defaults.search),
            if (imageTool == "模型内置图片生成") CUSTOM_IMAGE_TOOL else imageTool,
            draft.readStickers(draft.optJSONObject(DRAFT_STICKER_REGISTRATIONS)))
    }, json.optJSONObject("unsent")?.let(::readPending), assistants,
        json.optString("selectedAssistant", LocalAssistant.Default.id),
        json.optJSONArray("otherUnsent").objects().map(::readPending),
        lastThreads.keys().asSequence().associateWith(lastThreads::getString))
}

internal fun encodeWorkspace(saved: SavedWorkspace): JSONObject {
    val history = JSONArray(saved.history.map(::writeConversation))
    val drafts = JSONObject()
    for ((id, draft) in saved.drafts) {
        drafts.put(id, JSONObject().put("text", draft.text).put("attachments", writeAttachments(draft.attachments))
            .put("search", draft.search).put("imageTool", draft.imageTool).withDraftStickers(draft.stickers))
    }
    return JSONObject().put("history", history).put("drafts", drafts).put("unsent", saved.unsent?.let(::writeConversation))
        .put("assistants", JSONArray(saved.assistants.map { JSONObject().put("id", it.id).put("name", it.name).put("sidebarGroup", it.sidebarGroup)
            .put("systemPrompt", it.systemPrompt.takeIf(String::isNotEmpty)).put("chatModel", it.chatModel?.toJson())
            .put("manualPanelTools", it.manualPanelTools.takeIf { tools -> tools.isNotEmpty() }?.let { tools -> JSONArray(tools.map { tool -> tool.name }) })
            .put("avatarText", it.avatarText.takeIf(String::isNotEmpty)).put("contextLimit", it.contextLimit) }))
        .put("selectedAssistant", saved.selectedAssistant).put("lastThreads", JSONObject(saved.lastThreads))
        .put("otherUnsent", JSONArray(saved.otherUnsent.map(::writeConversation)))
}

internal fun readConversation(item: JSONObject, parameters: (JSONObject) -> Map<String, String> = ::readParameters) = Conversation(
    id = item.getString("id"), title = item.getString("title"),
    mode = Mode.valueOf(item.getString("mode")), pinned = item.optBoolean("pinned"),
    updatedAt = item.getLong("updatedAt"), messages = item.optJSONArray("messages").objects().map { readMessage(it, parameters) },
    environmentId = item.optional("environmentId"), assistantId = item.optString("assistantId", LocalAssistant.Default.id),
    archived = item.opt("archived")?.let { value -> require(value is Boolean); value } ?: false,
    panelActionsDenied = item.opt("panelActionsDenied")?.let { value -> require(value is Boolean); value } ?: false,
    contextStart = item.optional("contextStart"), titleSourceId = item.optional("titleSource"),
    versions = if (item.isNull("messageVersions")) emptyMap() else item.getJSONObject("messageVersions").let { groups ->
        groups.keys().asSequence().associateWith { id ->
            val group = groups.getJSONObject(id)
            MessageVersions(group.getInt("selected"), group.getJSONArray("others").objects().map { readMessage(it, parameters) })
        }
    },
    modelRoutes = item.optJSONObject("modelRoutes")?.let { json ->
        Mode.entries.mapNotNull { mode -> json.readRoute(mode.name)?.let { mode to it } }.toMap()
    })

internal fun writeConversation(c: Conversation) = JSONObject().put("id", c.id).put("title", c.title)
    .put("mode", c.mode.name).put("pinned", c.pinned).put("updatedAt", c.updatedAt)
    .put("messages", JSONArray(c.messages.map(::writeMessage))).put("environmentId", c.environmentId).put("assistantId", c.assistantId)
    .apply {
        if (c.archived) put("archived", true)
        if (c.panelActionsDenied) put("panelActionsDenied", true)
    }
    .put("contextStart", c.contextStart).put("titleSource", c.titleSourceId)
    .put("messageVersions", c.versions.takeIf { it.isNotEmpty() }?.let { groups ->
        JSONObject().apply { groups.forEach { (id, group) ->
            put(id, JSONObject().put("selected", group.selected).put("others", JSONArray(group.others.map(::writeMessage))))
        } }
    })
    .put("modelRoutes", c.modelRoutes?.let { routes -> JSONObject().apply { routes.forEach { (mode, r) -> put(mode.name, r.toJson()) } } })

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else
    (0 until length()).map { getJSONObject(it) }

private fun writeAttachments(attachments: List<Attachment>) = JSONArray(attachments.map {
    JSONObject().put("id", it.id).put("name", it.name).put("uri", it.uri)
        .put("imageKey", it.imageKey).put("mimeType", it.mimeType).put("width", it.width).put("height", it.height)
})

private fun readAttachments(array: JSONArray?) = array.objects().map {
    Attachment(it.getString("id"), it.getString("name"), it.optional("uri"), it.optional("imageKey"), it.optional("mimeType"),
        it.optInt("width").takeIf { width -> width > 0 }, it.optInt("height").takeIf { height -> height > 0 })
}

// Keep the pre-sticker JSON shape byte-compatible with the canonical thread package reader.
// Snapshots have no attachment URIs, catalog lookups, grants, pack metadata or notes.
private fun JSONObject.withStickers(stickers: List<MessageSticker>) = apply {
    if (stickers.isEmpty()) return@apply
    val ids = hashSetOf<String>()
    put("stickers", JSONArray(stickers.map { item ->
        require(ids.add(item.id))
        JSONObject().put("id", item.id).put("stickerId", item.stickerId).put("code", item.code)
            .put("emoji", item.emoji).put("preview", item.preview)
    }))
}

// Keep the five-field snapshot readable by previous versions. Local selection
// evidence is keyed by occurrence, never shared between two copies of a sticker.
internal const val DRAFT_STICKER_REGISTRATIONS = "stickerRegistrations"

private fun JSONObject.withDraftStickers(stickers: List<MessageSticker>) = withStickers(stickers).apply {
    val registrations = JSONObject()
    for (item in stickers) item.draftRegistration?.let { registrations.put(item.id, it) }
    if (registrations.length() > 0) put(DRAFT_STICKER_REGISTRATIONS, registrations)
}

private fun JSONObject.readStickers(registrations: JSONObject? = null): List<MessageSticker> {
    if (!has("stickers")) return emptyList()
    val items = getJSONArray("stickers")
    val ids = hashSetOf<String>()
    return List(items.length()) { index ->
        val row = items.getJSONObject(index)
        require(row.length() == 5)
        fun field(key: String) = requireNotNull(row.opt(key) as? String)
        val id = field("id")
        require(ids.add(id))
        MessageSticker(id, field("stickerId"), field("code"), field("emoji"), field("preview"),
            registrations?.opt(id) as? String)
    }
}

private fun JSONObject.optional(key: String): String? = if (isNull(key)) null else getString(key)

private fun TokenUsage.toStoredJson() = JSONObject()
    .put("inputTokens", inputTokens).put("outputTokens", outputTokens).put("totalTokens", totalTokens)
    .put("cachedInputTokens", cachedInputTokens).put("reasoningTokens", reasoningTokens)

private fun JSONObject.count(key: String): Long? = opt(key)?.toString()?.toLongOrNull()?.takeIf { it >= 0L }

// ChatArchive projects its portable message fields explicitly, in both directions.
// These monotonic instants belong only to the revision in this installation's history.
private fun RequestTimeline.toStoredJson() = JSONObject().put("number", number).put("start", startedMs)
    .put("body", firstBodyMs).put("tools", toolMs.takeIf { it.isNotEmpty() }?.let(::JSONArray)).put("end", endedMs)

private fun JSONArray?.readTimeline(): List<RequestTimeline> = buildList {
    val rounds = this@readTimeline ?: return@buildList
    for (i in 0 until rounds.length()) {
        val row = rounds.optJSONObject(i) ?: continue
        val number = row.optString("number").toIntOrNull() ?: continue
        val start = row.count("start") ?: continue
        if (number <= (lastOrNull()?.number ?: 0)) continue
        val end = row.count("end")?.takeIf { it >= start }
        val range = start..(end ?: Long.MAX_VALUE)
        val body = row.count("body")?.takeIf { it in range }
        val tools = row.optJSONArray("tools")
        val calls = (0 until (tools?.length() ?: 0)).mapNotNull { tools?.optString(it)?.toLongOrNull()?.takeIf(range::contains) }
        add(RequestTimeline(number, start, body, calls, end))
    }
}

private fun JSONObject.readUsage() = TokenUsage(
    inputTokens = count("inputTokens"), outputTokens = count("outputTokens"), totalTokens = count("totalTokens"),
    cachedInputTokens = count("cachedInputTokens"), reasoningTokens = count("reasoningTokens")
)

private fun RemoteModel.toJson() = JSONObject().put("providerId", providerId).put("modelId", modelId)

private fun JSONObject.readRoute(key: String): RemoteModel? =
    if (isNull(key)) null else getJSONObject(key).let { RemoteModel(it.getString("providerId"), it.getString("modelId")) }

internal fun messageHeader(id: String, role: Role): JSONObject = JSONObject().put("id", id).put("role", role.name)

internal fun writeMessage(m: Message): JSONObject = messageHeader(m.id, m.role)
    .put("source", m.sourceId).put("sourceAt", m.sourceCreatedAt).put("promptSource", m.promptSourceId)
    .put("text", m.text).put("status", m.status.name).put("createdAt", m.createdAt).put("model", m.model)
    .put("parameters", JSONObject(m.parameters)).put("attachments", writeAttachments(m.attachments)).put("prompt", m.prompt)
    .withStickers(m.stickers)
    .put("thought", m.thought).put("tool", m.tool).put("imageKeys", JSONArray(m.imageKeys))
    .put("remoteModel", m.remoteModel?.toJson())
    .put("totalTokens", m.reportedUsage?.contextTokens).put("usage", m.usage?.toStoredJson())
    .put("timing", m.timing?.let { JSONObject().put("firstTokenMs", it.firstTokenMs)
        .put("firstBodyMs", it.firstBodyMs).put("elapsedMs", it.elapsedMs) })
    .put("requestTimeline", m.requestTimeline.takeIf { it.isNotEmpty() }?.let { JSONArray(it.map(RequestTimeline::toStoredJson)) })
    .put("toolCalls", m.toolCalls.takeIf { it.isNotEmpty() }?.let { calls ->
        JSONArray(calls.map { JSONObject().put("name", it.name).put("state", it.state.name).put("bodyOffset", it.bodyOffset)
            .put("slot", it.slot).put("arguments", it.arguments).put("result", it.result).put("delivery", it.delivery?.name) })
    })
    .put("replySteps", m.replySteps.takeIf { it.isNotEmpty() }?.let { steps -> JSONArray(steps.map { step ->
        when (step) {
            is ReplyStep.Tool -> JSONObject().put("tool", step.slot)
            is ReplyStep.Thought -> JSONObject().put("thought", step.slot).put("bodyOffset", step.bodyOffset)
                .put("start", step.start).put("end", step.end)
        }.put("observedMs", step.observedMs)
    }) })
    .put("translation", m.translation?.let { JSONObject().put("language", it.language).put("text", it.text) })
    .put("continuesAssistant", m.continuesAssistant.takeIf { it })
    .put("error", m.error).put("replyTo", m.replyTo).put("imageInvocation", m.imageInvocation?.let {
        JSONObject().put("model", it.model).put("parameters", JSONObject(it.parameters)).put("remoteModel", it.remoteModel?.toJson())
    })

internal fun readMessage(j: JSONObject, readParams: (JSONObject) -> Map<String, String> = ::readParameters): Message {
    val keys = j.optJSONArray("imageKeys") ?: JSONArray()
    val parameters = j.optJSONObject("parameters") ?: JSONObject()
    return Message(id = j.getString("id"), role = Role.valueOf(j.getString("role")), text = j.optString("text"),
        status = Generation.valueOf(j.getString("status")), createdAt = j.getLong("createdAt"),
        sourceId = j.optional("source") ?: j.getString("id"), sourceCreatedAt = j.optLong("sourceAt", j.getLong("createdAt")),
        promptSourceId = j.optional("promptSource"),
        model = j.optString("model"), parameters = readParams(parameters),
        attachments = readAttachments(j.optJSONArray("attachments")), prompt = j.optString("prompt"),
        stickers = j.readStickers(),
        thought = j.optString("thought"), tool = j.optional("tool"), imageKeys = (0 until keys.length()).map { keys.getString(it) },
        remoteModel = j.readRoute("remoteModel"),
        totalTokens = j.count("totalTokens"), usage = j.optJSONObject("usage")?.readUsage(),
        continuesAssistant = j.optBoolean("continuesAssistant", false),
        requestTimeline = j.optJSONArray("requestTimeline").readTimeline(),
        timing = j.optJSONObject("timing")?.let { ReplyTiming(it.count("firstTokenMs"), it.count("firstBodyMs"), it.count("elapsedMs")) },
        toolCalls = j.optJSONArray("toolCalls").objects().mapNotNull { call ->
            ToolCallState.entries.find { it.name == call.optString("state") }?.let { state ->
                ReplyToolCall(call.optString("name"), state, call.optInt("bodyOffset", -1).takeIf { it >= 0 },
                    call.optional("arguments"), call.optional("result"), call.optInt("slot", -1).takeIf { it >= 0 },
                    ToolResultDelivery.entries.find { it.name == call.optional("delivery") })
            }
        },
        translation = j.optJSONObject("translation")?.let { ReplyTranslation(it.optString("language"), it.optString("text")) },
        error = j.optional("error"), replyTo = j.optional("replyTo"), imageInvocation = j.optJSONObject("imageInvocation")?.let {
            val imageParameters = it.getJSONObject("parameters")
            ImageInvocation(it.getString("model"), imageParameters.keys().asSequence().associateWith(imageParameters::getString),
                it.readRoute("remoteModel"))
        }).withSavedSteps(j.optJSONArray("replySteps"))
}

// Old histories have only the aggregate thought. If optional ordering is unreadable,
// retain that text and every original call instead of showing a partial reconstruction.
private fun Message.withSavedSteps(array: JSONArray?): Message {
    if (array == null || array.length() == 0) return this
    val remainingCalls = toolCalls.mapNotNull { it.slot }.toMutableSet()
    val thoughts = mutableSetOf<Int>()
    val steps = mutableListOf<ReplyStep>()
    var lastEnd = 0
    for (i in 0 until array.length()) {
        val step = array.optJSONObject(i) ?: return this
        if (step.has("tool")) {
            val slot = step.optInt("tool", -1)
            if (!remainingCalls.remove(slot)) return this
            steps += ReplyStep.Tool(slot, step.count("observedMs"))
        } else {
            val slot = step.optInt("thought", -1)
            val offset = step.optInt("bodyOffset", -1)
            val start = step.optInt("start", -1)
            val end = step.optInt("end", -1)
            if (slot < 0 || !thoughts.add(slot) || offset !in 0..text.length ||
                start < lastEnd || end <= start || end > thought.length ||
                (lastEnd until start).any { !thought[it].isWhitespace() }) return this
            steps += ReplyStep.Thought(slot, offset, start, end, step.count("observedMs"))
            lastEnd = end
        }
    }
    if (remainingCalls.isNotEmpty() || toolCalls.size + thoughts.size != steps.size ||
        (lastEnd until thought.length).any { !thought[it].isWhitespace() }) return this
    return copy(replySteps = steps)
}
