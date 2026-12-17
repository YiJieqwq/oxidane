package io.oxidane.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import io.oxidane.reader.ReplyBook
import io.oxidane.reader.ReplyPage
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import kotlinx.coroutines.*

private fun pickArchive(owner: Frame): File? {
    val dialog = FileDialog(owner, "Open thread package", FileDialog.LOAD)
    return try {
        dialog.isVisible = true
        dialog.files.firstOrNull()
    } finally {
        dialog.dispose()
    }
}

internal data class Reading(val book: ReplyBook, val page: ReplyPage, val number: Int)

internal class ArchiveOpening(private val scope: CoroutineScope) {
    private var latest: Job? = null

    fun start(load: suspend () -> Reading, publish: (Result<Reading>) -> Unit): Job {
        latest?.cancel()
        return scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    Result.success(load())
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            // Returning to the UI dispatcher observes cancellation even if ZIP I/O finished late.
            ensureActive()
            publish(result)
        }.also { latest = it }
    }
}

fun main() = application {
    Window(onCloseRequest = ::exitApplication, title = "Oxidane · Thread reader") {
        MaterialTheme {
            Surface(Modifier.fillMaxSize()) { Reader { pickArchive(window) } }
        }
    }
}

@Composable
private fun Reader(pick: () -> File?) {
    val scope = rememberCoroutineScope()
    val opening = remember(scope) { ArchiveOpening(scope) }
    var reading by remember { mutableStateOf<Reading?>(null) }
    var status by remember { mutableStateOf("") }
    var size by remember { mutableIntStateOf(16) }

    fun open(file: File) {
        reading = null
        status = "Opening ${file.name}…"
        val pageSize = size
        opening.start({
            val book = ReplyBook.open(file)
            Reading(book, book.page(size = pageSize), 1)
        }) { result ->
            result.onSuccess { reading = it; status = "" }.onFailure { error ->
                val reason = error.message.orEmpty()
                status = when {
                    reason.startsWith("Unsupported") || reason.contains("limit exceeded") ||
                        reason.contains("32 MiB limit") -> reason
                    else -> "Could not read this file as a valid Oxidane thread package."
                }
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { pick()?.let(::open) }) { Text("Open…") }
            Spacer(Modifier.width(16.dp))
            Text(reading?.book?.thread ?: status, style = MaterialTheme.typography.titleMedium)
        }
        val current = reading ?: return@Column
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(enabled = current.page.hasPrevious, onClick = {
                scope.launch(start = CoroutineStart.UNDISPATCHED) { reading = current.copy(page = current.book.page(current.page.turns.first().cursor, true, size), number = current.number - 1) }
            }) { Text("Previous") }
            Text("Page ${current.number}")
            OutlinedButton(enabled = current.page.hasNext, onClick = {
                scope.launch(start = CoroutineStart.UNDISPATCHED) { reading = current.copy(page = current.book.page(current.page.turns.last().cursor, size = size), number = current.number + 1) }
            }) { Text("Next") }
            var menu by remember { mutableStateOf(false) }
            Box {
                TextButton(onClick = { menu = true }) { Text("$size / page ▾") }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    for (limit in listOf(1, 16)) DropdownMenuItem(text = { Text("$limit / page") }, onClick = {
                        menu = false
                        size = limit
                        scope.launch(start = CoroutineStart.UNDISPATCHED) { reading = Reading(current.book, current.book.page(size = limit), 1) }
                    })
                }
            }
        }
        if (current.page.turns.isEmpty()) Text("No turns in this thread.")
        key(current.book, current.page) {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(current.page.turns, key = { it.id }) { turn ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        HorizontalDivider()
                        Text(turn.id, style = MaterialTheme.typography.titleSmall)
                        if (turn.replies.isEmpty()) Text("No selected reply.", style = MaterialTheme.typography.labelMedium)
                        for (reply in turn.replies) {
                            Text("Assistant · v${reply.version}", style = MaterialTheme.typography.labelMedium)
                            SelectionContainer { Text(reply.text) }
                        }
                    }
                }
            }
        }
    }
}
