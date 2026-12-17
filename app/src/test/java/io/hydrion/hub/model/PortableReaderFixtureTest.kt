package io.hydrion.hub.model

import io.hydrion.hub.timeline.Outcome
import io.hydrion.hub.timeline.TurnWindow
import kotlinx.coroutines.runBlocking
import java.io.File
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
class PortableReaderFixtureTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun androidExportsTwoTurnsWithDifferentRailStates() = runBlocking {
        val store = ThreadChatStore(temp.newFolder())
        val q = Message(role = Role.User, id = "q1", sourceId = "prompt-one", text = "Synthetic question")
        val a = Message(role = Role.Assistant, id = "a1", sourceId = "first-answer", replyTo = q.id, text = "Synthetic answer")
        val q2 = q.copy(id = "q2", sourceId = "prompt-two")
        val branch = Conversation(id = "reader-sample", messages = listOf(q, a, q2))
            .appendEdit(a, "Selected synthetic version", 100)
        store.stageFork(branch)
        val changes = HistoryChanges()
        check(store.write(changes.full(SavedWorkspace(history = listOf(branch)))))
        val a2 = a.copy(id = "a2", sourceId = "local-answer", replyTo = q2.id)
        val saved = branch.copy(messages = branch.messages + a2)
        check(store.write(changes.full(SavedWorkspace(history = listOf(saved)))))
        ChatDispatch(store, branch.id, a2) { true }.also {
            it.beforeWrite(local = true)
            it.finish(Outcome.COMPLETED)
        }
        val view = requireNotNull(store.openCardView(branch.id))
        assertEquals(listOf(false, true), view.landmarks(listOf(1, 2)).map { it.complete })
        assertEquals(listOf("turn:q1", "turn:q2"), view.cards(TurnWindow.After(0), 2).cards.map { it.recorded.turn.id })
        val zip = File(temp.newFolder(), "reader-sample.zip")
        ThreadTransfer(RuntimeEnvironment.getApplication(), store).export(branch.id, zip)
        System.getenv("OXIDANE_SYNTHETIC_READER_ZIP")?.let { zip.copyTo(File(it)) }
        Unit
    }
}
