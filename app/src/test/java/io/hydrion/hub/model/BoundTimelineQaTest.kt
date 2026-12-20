package io.hydrion.hub.model

import android.content.Context
import io.hydrion.hub.timeline.Outcome
import io.hydrion.hub.timeline.RecordedTimelineView
import io.hydrion.hub.timeline.TurnWindow
import io.hydrion.hub.timeline.preview.findInThread
import io.hydrion.hub.timeline.query.TimelineQuery
import java.io.File
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class BoundTimelineQaTest {
    @get:Rule val temp = TemporaryFolder()
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val thread = "e85effea-b71b-472e-bbcb-3d695f45a7a1"
    private val original = "OakBeforeReplacement"
    private val imported = "MapleAfterReplacement"

    // Both incarnations deliberately have identical turn IDs, source IDs and event counts.
    private suspend fun record(store: ThreadChatStore, marker: String) {
        val user = Message(id = "question", role = Role.User, text = marker)
        val reply = Message(id = "answer", role = Role.Assistant, text = "Synthetic answer",
            replyTo = user.id, promptSourceId = user.sourceId)
        val chat = Conversation(id = thread, messages = listOf(user, reply))
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat)))))
        val dispatch = ChatDispatch(store, thread, reply) { true }
        dispatch.inputs = listOf(user)
        dispatch.beforeWrite(local = true)
        dispatch.finish(Outcome.COMPLETED)
    }

    private suspend fun hits(view: RecordedTimelineView, marker: String): Int {
        val query = TimelineQuery.parse("thread:$thread is:item from:user keyword:$marker")
        assertNull(query.problem)
        return view.findInThread(query, app.resources, ZoneOffset.UTC).size
    }

    private data class Windows(val a: ThreadChatStore, val b: ThreadChatStore, val held: RecordedTimelineView)

    private suspend fun replace(): Windows {
        val source = ThreadChatStore(temp.newFolder("archive-source"))
        record(source, imported)
        val archive = File(temp.root, "replacement.hydrion")
        ThreadTransfer(app, source).export(thread, archive)

        val root = temp.newFolder("workspace")
        record(ThreadChatStore(root), original)
        val a = ThreadChatStore(root)
        val b = ThreadChatStore(root, a.processId)
        assertEquals(original, a.load().history.single().messages.first().text)
        assertEquals(original, b.load().history.single().messages.first().text)
        val instance = checkNotNull(a.editorInstance(thread))
        assertEquals(instance, b.editorInstance(thread))
        val held = checkNotNull(a.openCardView(thread))
        assertEquals(1, hits(held, original))
        assertEquals(0, hits(held, imported))
        val revision = a.revision.value

        assertTrue(b.write(HistoryChanges().full(SavedWorkspace())))
        assertTrue(b.load().history.isEmpty())
        val restored = ThreadTransfer(app, b).importThread(archive).first
        assertEquals(thread, restored.id)
        assertEquals(imported, restored.messages.first().text)
        assertNotEquals(instance, checkNotNull(b.editorInstance(thread)))
        assertEquals(instance, a.editorInstance(thread))
        assertTrue(a.revision.value > revision)
        assertEquals(held.watermark, checkNotNull(b.openCardView(thread)).watermark)
        return Windows(a, b, held)
    }

    @Test fun staleWindowCannotReopenDuringTimelineRefresh() = runBlocking {
        val a = replace().a
        val binding = checkNotNull(a.editorInstance(thread))
        // A revision refresh drops the old reader and opens a fresh one by thread ID.
        val reopened = try {
            a.openCardView(thread)
        } catch (denied: IllegalStateException) {
            assertEquals("Timeline thread changed", denied.message)
            null
        }
        if (reopened != null) {
            assertEquals("A's newly opened timeline matched B's replacement", 0, hits(reopened, imported))
            assertTrue(reopened.cards(TurnWindow.Before(Long.MAX_VALUE), 1).cards.isEmpty())
        }
        assertEquals(binding, a.editorInstance(thread))
    }

    @Test fun heldReaderCannotPageIntoTheReplacementAtTheSameWatermark() = runBlocking {
        val held = replace().held
        val denied = runCatching { held.cards(TurnWindow.Before(Long.MAX_VALUE), 1) }
        assertTrue("The old reader must reject a changed thread instance", denied.exceptionOrNull() is IllegalStateException)
    }

    @Test fun importingWindowCanSearchOnlyItsNewInstance() = runBlocking {
        val b = replace().b
        val current = checkNotNull(b.openCardView(thread))
        assertEquals(1, hits(current, imported))
        assertEquals(0, hits(current, original))
    }

    @Test fun coldInspectionHandleCanReadThePublishedInstanceWithoutBindingAnEditor() = runBlocking {
        val b = replace().b
        val cold = ThreadChatStore(b.root)
        val view = checkNotNull(cold.openCardView(thread))
        assertEquals(1, hits(view, imported))
        assertEquals(0, hits(view, original))
    }
}
