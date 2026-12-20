package io.hydrion.hub.ui.stickers

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Paint
import android.net.Uri
import android.util.LruCache
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.hydrion.hub.R
import io.hydrion.hub.model.MessageSticker
import io.hydrion.hub.stickers.*
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal data class Transfer(val done: Int, val total: Int)
internal class StickerExport(val items: List<Sticker>, val archive: Boolean) {
    val id: String = UUID.randomUUID().toString()
}

// Keep the exact sheet, order and selected metadata across the document picker.
// The result only carries a token. Never rebuild a ZIP from a later selection.
private class AtlasExport(
    val plan: List<AtlasPage>, val position: Int, val image: Bitmap,
    val library: Map<String, Sticker>, val captions: Map<String, String>,
) {
    val id: String = UUID.randomUUID().toString()
}

// A different window can remove and reinstall an original with a new pack number.
// Serialize the on-disk metadata check and staging with local library removals only.
private val originalMembership = Mutex()

internal class StickerViewModel(
    app: Application,
    private val api: TelegramStickers,
    private val chats: ChatStickerStore = ChatStickerStore(app),
) : AndroidViewModel(app) {
    constructor(app: Application) : this(app, TelegramStickers())

    val store = StickerStore(app)
    private val notes = StickerNotes(app)
    private var annotations by mutableStateOf<Map<String, StickerNote>>(emptyMap())
    val favorites: Set<String> by derivedStateOf { annotations.filterValues { it.favorite }.keys }
    private val chatLock = Mutex()
    var shelfRevision by mutableIntStateOf(0)
        private set
    private val prefs = app.getSharedPreferences("sticker-keyboard", 0)
    private fun recent(name: String) = prefs.getString(name, null)?.split(' ')?.filter(String::isNotEmpty).orEmpty()
    private val thumbs = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val previewSlots = Semaphore(3)
    private val clipLock = Mutex()
    private var clip: Pair<String, ByteArray>? = null
    private var lookupJob: Job? = null
    private var downloadJob: Job? = null
    private var libraryJob: Job? = null
    private var scan: Job? = null
    private var revision = 0
    var provider by mutableStateOf(prefs.getString("origin", DEFAULT_STICKER_PROVIDER).orEmpty())
        private set
    var emoji by mutableStateOf<List<EmojiEntry>>(emptyList())
        private set
    var recentEmoji by mutableStateOf(recent("emoji"))
        private set
    var recentStickers by mutableStateOf(recent("stickers"))
        private set
    var saved by mutableStateOf<Map<String, Sticker>>(emptyMap())
        private set
    var pack by mutableStateOf<TelegramSet?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var loadingLibrary by mutableStateOf(true)
        private set
    var adding by mutableStateOf(false)
        private set
    var transfer by mutableStateOf<Transfer?>(null)
        private set
    var lookupError by mutableStateOf<Int?>(null)
        private set
    var failed by mutableIntStateOf(0)
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    var pendingExport: StickerExport? = null
    private var pendingAtlas: AtlasExport? = null
    var exportingAtlas by mutableStateOf<String?>(null)
        private set
    var atlasResult by mutableStateOf<Pair<String, Int>?>(null)
        private set

    init {
        viewModelScope.launch {
            emoji = withContext(Dispatchers.IO) {
                // Test complete sequences against the device font once, off the UI thread.
                val paint = Paint()
                readEmoji(app).mapNotNull { entry ->
                    if (!paint.hasGlyph(entry.emoji)) null
                    else entry.copy(variants = entry.variants.filter(paint::hasGlyph))
                }
            }
        }
        refresh()
    }

    fun alert(id: Int) {
        notice = getApplication<Application>().getString(id)
    }

    fun dismissNotice() { notice = null }

    private fun push(name: String, old: List<String>, value: String): List<String> {
        val updated = (listOf(value) + (old - value)).take(48)
        prefs.edit { putString(name, updated.joinToString(" ")) }
        return updated
    }

    fun rememberEmoji(value: String) { recentEmoji = push("emoji", recentEmoji, value) }

    fun caption(key: String): String = annotations[key]?.caption.orEmpty()

    fun setCaption(key: String, value: String) = editNote(key) { notes.setCaption(key, value) }

    fun toggleFavorite(key: String, onChanged: (Boolean) -> Unit = {}) =
        editNote(key, { onChanged(it.favorite) }) { notes.toggleFavorite(key) }

    private fun editNote(key: String, onChanged: (StickerNote) -> Unit = {}, commit: () -> StickerNote) {
        if (key !in saved) return
        viewModelScope.launch {
            val committed = try {
                chatLock.withLock {
                    if (key !in saved) return@launch
                    val note = withContext(Dispatchers.IO) { commit() }
                    revision++
                    annotations = if (note == StickerNote()) annotations - key else annotations + (key to note)
                    note
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                alert(R.string.sticker_library_note_failed)
                return@launch
            }
            onChanged(committed)
        }
    }

    suspend fun candidates(thread: String): List<ChatSticker> = chatLock.withLock {
        // Keep each pack's tab in place when a mixed atlas was registered in another order.
        withContext(Dispatchers.IO) { chats.list(thread) }
    }

    private suspend fun <T> withOriginals(items: List<Sticker>, action: () -> T): T = withContext(Dispatchers.IO) {
        originalMembership.withLock {
            check(items.all { store.find(it.key) == it })
            action()
        }
    }

    private fun updateCandidates(
        adding: Sticker? = null, onChanged: () -> Unit = {}, block: ChatStickerStore.() -> Boolean,
    ) {
        viewModelScope.launch {
            val changed = try {
                chatLock.withLock {
                    // A queued add may have waited for a simultaneous library deletion.
                    if (adding != null && saved[adding.key] != adding) return@launch
                    val applied = if (adding != null) withOriginals(listOf(adding)) { chats.block() }
                        else withContext(Dispatchers.IO) { chats.block() }
                    if (adding != null) recentStickers = push("stickers", recentStickers, adding.key)
                    shelfRevision++
                    applied
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                alert(R.string.sticker_failed)
                return@launch
            }
            if (changed) onChanged()
        }
    }

    fun toggleCandidate(
        thread: String, item: Sticker, onChanged: (Boolean) -> Unit = {}, confirm: (ChatSticker) -> Unit,
    ) {
        viewModelScope.launch {
            val result = try {
                chatLock.withLock {
                    if (saved[item.key] != item) return@launch
                    val applied = withOriginals(listOf(item)) { chats.toggle(thread, item) }
                    if (applied.added) recentStickers = push("stickers", recentStickers, item.key)
                    shelfRevision++
                    applied
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                alert(R.string.sticker_failed)
                return@launch
            }
            if (result.confirm != null) confirm(result.confirm)
            else if (result.added || result.removed) onChanged(result.added)
        }
    }

    fun addCandidate(thread: String, item: Sticker, onChanged: () -> Unit = {}) {
        if (saved[item.key] != item) return
        updateCandidates(item, onChanged) { addAll(thread, listOf(item)) > 0 }
    }

    fun addCandidates(
        thread: String, items: List<Sticker>, isCurrent: () -> Boolean, onDone: (List<String>?) -> Unit,
    ) {
        val batch = items.distinctBy { it.key }
        viewModelScope.launch {
            val result = try {
                chatLock.withLock {
                    if (batch.isEmpty() || !isCurrent()) return@withLock null
                    check(batch.all { saved[it.key] == it })
                    val added = withOriginals(batch) { chats.stageNew(thread, batch) }
                    if (added.isNotEmpty()) {
                        recentStickers = (added.asReversed() + recentStickers).distinct().take(48)
                        prefs.edit { putString("stickers", recentStickers.joinToString(" ")) }
                    }
                    shelfRevision++
                    if (isCurrent()) {
                        if (added.isEmpty()) alert(R.string.sticker_library_batch_already_added)
                        else notice = getApplication<Application>().resources.getQuantityString(
                            R.plurals.sticker_library_batch_added, added.size, added.size)
                    }
                    added
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (isCurrent()) alert(R.string.sticker_library_batch_failed)
                null
            }
            onDone(result)
        }
    }

    fun removeFromChat(thread: String, entry: ChatSticker, onChanged: () -> Unit = {}) {
        updateCandidates(onChanged = onChanged) { removeSticker(thread, entry.key, confirmedSheet = entry.sheet) }
    }

    suspend fun enablePreview(thread: String, id: String, enabled: Boolean) = chatLock.withLock {
        val changed = withContext(Dispatchers.IO) { chats.setEnabled(thread, id, enabled) }
        shelfRevision++
        changed
    }

    suspend fun prepareSticker(thread: String, entry: ChatSticker): MessageSticker = chatLock.withLock {
        val item = saved.getValue(entry.key)
        withContext(Dispatchers.IO) {
            store.draftSticker(chats.access(thread), entry, item)
        }
    }

    fun removeCandidates(thread: String, ids: Set<String>, onChanged: () -> Unit = {}) {
        updateCandidates(onChanged = onChanged) { remove(thread, ids) }
    }

    /** Validate and remove the exact rows the user saw, including any confirmed sheet grants. */
    fun unstageSelection(
        thread: String, rows: List<ChatSticker>, current: () -> Boolean, done: (Boolean) -> Unit,
    ) {
        viewModelScope.launch {
            val changed = try {
                chatLock.withLock {
                    if (!current()) return@withLock false
                    val removed = withContext(Dispatchers.IO) { chats.removeSelection(thread, rows) }
                    // Also refresh stale selections rejected after a change in a different window.
                    shelfRevision++
                    if (!removed && current()) alert(R.string.sticker_staging_changed)
                    removed
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (current()) alert(R.string.sticker_unstage_failed)
                false
            }
            done(changed)
        }
    }

    suspend fun page(thread: String, id: String): LocalAtlas = withContext(Dispatchers.IO) {
        chats.page(thread, id)
    }

    suspend fun savePreviews(
        thread: String, plan: List<AtlasPage>, pageIndex: Int, image: Bitmap, names: List<StickerLabel>,
        enable: Boolean = false,
    ) {
        chatLock.withLock {
            val library = saved
            val batch = plan.flatMap { it.entries }
            check(names == atlasLabels(plan[pageIndex].entries, library))
            try {
                store.withAtlasPages(plan, library, pageIndex, image) { pages ->
                    chats.appendPages(thread, batch, pages, enable)
                }
            } finally {
                shelfRevision++
            }
        }
    }

    fun removePreview(thread: String, id: String, onChanged: () -> Unit = {}) {
        updateCandidates(onChanged = onChanged) { removePage(thread, id) }
    }

    fun chooseProvider(origin: String) {
        require(origin.isEmpty() || stickerOrigin(origin) == origin)
        if (provider == origin) return
        closeLookup()
        cancelTransfer()
        pack = null
        provider = origin
        prefs.edit { putString("origin", origin) }
    }

    fun closeLookup() {
        lookupJob?.cancel()
        lookupJob = null
        loading = false
        lookupError = null
    }

    fun lookup(input: String) {
        if (transfer != null || provider.isEmpty()) return
        closeLookup()
        pack = null
        failed = 0
        val name = telegramSetName(input)
        if (name == null) {
            lookupError = R.string.sticker_invalid
            return
        }
        val origin = provider
        loading = true
        lookupJob = viewModelScope.launch {
            try {
                pack = withContext(Dispatchers.IO) { api.fetch(origin, name) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                lookupError = when ((e as? StickerHttpException)?.status) {
                    400, 404 -> R.string.sticker_not_found
                    429 -> R.string.sticker_rate_limit
                    else -> R.string.sticker_lookup_failed
                }
            } finally {
                if (currentCoroutineContext()[Job]?.isActive == true) loading = false
            }
        }
    }

    /** Only reuse artwork from the same installed sticker while its larger preview loads. */
    fun cachedLocalPreview(item: Sticker): Bitmap? {
        if (saved[item.key] != item) return null
        return thumbs.get("${item.key}-512-true") ?: thumbs.get("${item.key}-224-true")
    }

    suspend fun thumbnail(item: Sticker, remote: TelegramSticker?, edge: Int = 224): Bitmap {
        val local = saved.containsKey(item.key)
        val id = "${item.key}-$edge-$local"
        thumbs.get(id)?.let { return it }
        return previewSlots.withPermit {
            thumbs.get(id)?.let { return@withPermit it }
            val origin = provider
            if (!local) check(remote != null && remote.item == item && pack?.origin == origin && pack?.items?.contains(remote) == true)
            val result = withContext(Dispatchers.IO) {
                if (local) store.thumbnail(item, edge)
                else {
                    check(remote != null && (!remote.item.format.usePoster || remote.thumbnailId != null) && origin.isNotEmpty())
                    stickerBitmap(api.media(origin, remote, preview = true), edge)
                }
            }
            thumbs.put(id, result)
            result
        }
    }

    // Telegram video thumbnails are static. Read the clip only when its detail is opened.
    // A subsequent download of that same item can reuse the bytes without another request.
    suspend fun previewClip(item: Sticker, remote: TelegramSticker?): ByteArray {
        check(item.format == StickerFormat.Video)
        if (saved.containsKey(item.key)) return withContext(Dispatchers.IO) {
            store.original(item).inputStream().use { it.readStickerBytes(MAX_STICKER_BYTES) }
        }
        val origin = provider
        check(remote != null && remote.item == item && pack?.origin == origin && pack?.items?.contains(remote) == true)
        return withContext(Dispatchers.IO) {
            clipLock.withLock {
                original(origin, remote).also {
                    validateStickerVideo(it)
                    clip = item.key to it
                }
            }
        }
    }

    private suspend fun original(origin: String, file: TelegramSticker) =
        clip?.takeIf { it.first == file.item.key }?.second ?: api.media(origin, file, false)

    fun download(keys: Set<String>) {
        val set = pack ?: return
        if (transfer != null || provider != set.origin || loadingLibrary) return
        val todo = set.items.filter { it.item.key in keys && it.item.key !in saved }
        if (todo.isEmpty()) return
        failed = 0
        transfer = Transfer(0, todo.size)
        downloadJob = viewModelScope.launch {
            try {
                val slots = Semaphore(3)
                coroutineScope {
                    for (file in todo) launch {
                        slots.withPermit {
                            try {
                                val installed = withContext(Dispatchers.IO) {
                                    val bytes = if (file.item.format == StickerFormat.Video)
                                        clipLock.withLock { original(set.origin, file) }
                                    else api.media(set.origin, file, preview = false)
                                    val poster = if (file.item.format.usePoster) {
                                        requireNotNull(file.thumbnailId)
                                        api.media(set.origin, file, preview = true)
                                    } else null
                                    currentCoroutineContext().ensureActive()
                                    store.install(file.item, bytes, poster)
                                }
                                rememberSaved(installed)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                failed++
                            }
                            transfer = transfer?.let { it.copy(done = it.done + 1) }
                        }
                    }
                }
            } finally {
                transfer = null
                // Atomic writes that completed just as cancellation arrived are still valid.
                if (currentCoroutineContext()[Job]?.isCancelled == true) refresh()
            }
        }
    }

    fun cancelTransfer() { downloadJob?.cancel() }

    private fun rememberSaved(item: Sticker) {
        revision++
        saved = mapOf(item.key to item) + saved
    }

    private fun refresh() {
        scan?.cancel()
        scan = viewModelScope.launch {
            // Don't reintroduce a just-deleted item when an older scan finishes.
            while (true) {
                val start = revision
                val (items, personal) = withContext(Dispatchers.IO) {
                    val library = store.load()
                    library to buildMap<String, StickerNote> {
                        for (item in library) {
                            val note = notes.get(item.key)
                            if (note != StickerNote()) put(item.key, note)
                        }
                    }
                }
                if (start != revision) continue
                saved = items.associateBy { it.key }
                annotations = personal
                break
            }
            loadingLibrary = false
        }
    }

    fun addImages(uris: List<Uri>) {
        if (uris.isEmpty() || libraryJob?.isActive == true) return
        libraryJob = viewModelScope.launch {
            adding = true
            try {
                var errors = 0
                for (uri in uris.distinct()) {
                    try {
                        rememberSaved(withContext(Dispatchers.IO) { store.importImage(uri) })
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        errors++
                    }
                }
                if (errors != 0) {
                    notice = getApplication<Application>().resources.getQuantityString(
                        R.plurals.sticker_unreadable, errors, errors)
                } else alert(R.string.sticker_added)
            } finally {
                adding = false
            }
        }
    }

    fun remove(items: List<Sticker>) {
        if (transfer != null || libraryJob?.isActive == true) return
        libraryJob = viewModelScope.launch {
            try {
                for (item in items) {
                    chatLock.withLock {
                        withContext(Dispatchers.IO) {
                            originalMembership.withLock {
                                chats.forgetAsset(item.key)
                                store.remove(item)
                            }
                        }
                        revision++
                        shelfRevision++
                        saved = saved - item.key
                        annotations = annotations - item.key
                        recentStickers = recentStickers - item.key
                    }
                }
                prefs.edit { putString("stickers", recentStickers.joinToString(" ")) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                alert(R.string.sticker_failed)
            }
        }
    }

    suspend fun beginAtlasExport(
        plan: List<AtlasPage>, position: Int, image: Bitmap, labels: List<StickerLabel>,
    ): String = chatLock.withLock {
        check(exportingAtlas == null)
        val keys = plan.flatMap { it.entries }.map { it.key }
        val library = keys.associateWith { saved.getValue(it) }
        check(labels == atlasLabels(plan[position].entries, library))
        // Another window may have cleared a note since this library loaded.
        // Read only the selected notes and freeze them before opening the picker.
        val captions = withContext(Dispatchers.IO) { keys.associateWith(notes::caption) }
        val export = AtlasExport(plan, position, image, library, captions)
        pendingAtlas = export
        atlasResult = null
        exportingAtlas = export.id
        export.id
    }

    private fun finishAtlasExport(request: AtlasExport, uri: Uri?, error: Int?) {
        pendingAtlas = null
        if (uri == null) {
            if (error != null) atlasResult = request.id to error
            exportingAtlas = null
            return
        }
        viewModelScope.launch {
            try {
                store.exportAtlas(uri, request.plan, request.library, request.position, request.image, request.captions,
                    getApplication<Application>().getString(R.string.sticker_local))
                atlasResult = request.id to R.string.sticker_saved
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                atlasResult = request.id to R.string.sticker_save_failed
            } finally {
                exportingAtlas = null
            }
        }
    }

    fun finishExport(id: String?, uri: Uri?, error: Int? = null) {
        if (id == null) return
        pendingAtlas?.takeIf { it.id == id }?.let { return finishAtlasExport(it, uri, error) }
        val pending = pendingExport?.takeIf { it.id == id }
        if (pending == null) {
            // Process death can restore the picker ticket but not its private snapshot.
            if (exportingAtlas == null && pendingExport == null && (uri != null || error != null)) {
                atlasResult = id to R.string.sticker_save_failed
            }
            return
        }
        pendingExport = null
        if (error != null) alert(error)
        if (uri == null) return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { store.export(pending.items, uri, pending.archive) }
                alert(R.string.sticker_saved)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                alert(R.string.sticker_save_failed)
            }
        }
    }
}
