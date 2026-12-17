package io.oxidane.reader

import io.hydrion.hub.timeline.TurnWindow
import io.hydrion.hub.timeline.turnPage
import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat

private fun hashFile(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(65536)
        var remaining = MAX_PACKAGE_BYTES
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            require(n <= remaining)
            remaining -= n
            digest.update(buffer, 0, n)
        }
    }
    return HexFormat.of().formatHex(digest.digest())
}

fun main(args: Array<String>) = runBlocking {
    require(args.size in 1..2) { "Usage: PackageCliKt THREAD.zip [page-size 1..128]" }
    val file = File(args[0])
    val limit = args.getOrNull(1)?.toInt() ?: 16
    require(limit in 1..128 && file.isFile && file.length() in 1..MAX_PACKAGE_BYTES.toLong())
    val before = hashFile(file)
    val timeline = readPackage(file)
    println("thread=${timeline.thread} sha256=$before")
    var cursor = 0L
    var page = 0
    while (true) {
        val rows = timeline.turnPage(TurnWindow.After(cursor), limit)
        if (rows.isEmpty()) break
        println("page=${++page}")
        for (row in rows) {
            println("turn=${row.id} cursor=${row.cursor} complete=${row.complete}")
            for ((revision, role, copied) in row.selected) {
                println("  message=${revision.messageId} source=${revision.sourceId} version=${revision.version} role=$role copied=$copied")
            }
        }
        cursor = rows.last().cursor
    }
    val after = hashFile(file)
    check(after == before) { "Source changed during read" }
    println("sha256After=$after")
}
