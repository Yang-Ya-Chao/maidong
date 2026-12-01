package com.local.ktv

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class IgebaCatalogUpdateTest {
    @Test fun catalogRequestsRetryTransient502Responses() {
        val attempts = AtomicInteger()
        val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val worker = Thread {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                client.use { socket ->
                    val input = socket.getInputStream().buffered()
                    fun readLine(): String = buildString {
                        while (true) {
                            val b = input.read()
                            if (b < 0 || b == 10) break
                            if (b != 13) append(b.toChar())
                        }
                    }
                    readLine()
                    var len = 0
                    while (true) {
                        val line = readLine()
                        if (line.isEmpty()) break
                        if (line.lowercase().startsWith("content-length:")) {
                            len = line.substringAfter(':').trim().toInt()
                        }
                    }
                    repeat(len) { input.read() }
                    val n = attempts.incrementAndGet()
                    val head: String
                    val body: ByteArray
                    if (n < 3) {
                        body = "Bad Gateway".toByteArray(Charsets.UTF_8)
                        head = "HTTP/1.1 502 Bad Gateway\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    } else {
                        body = JSONObject().put("Tags", JSONArray(listOf("国语"))).toString().toByteArray(Charsets.UTF_8)
                        head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    }
                    socket.getOutputStream().use {
                        it.write(head.toByteArray(Charsets.US_ASCII))
                        it.write(body)
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val previous = IgebaApiClient.cloudUrlOverride
        try {
            IgebaApiClient.cloudUrlOverride = "http://127.0.0.1:${server.localPort}/cloud.php"
            val tags = IgebaApiClient.tags()
            assertEquals(listOf("国语"), tags)
            assertEquals(3, attempts.get())
        } finally {
            IgebaApiClient.cloudUrlOverride = previous
            server.close()
            worker.join(3000)
        }
    }

    @Test fun checkRemoteCatalogUsesLanguageTagsAndNeverSendsEmptyFilter() {
        val recorded = CopyOnWriteArrayList<Triple<String, String, JSONObject>>()
        val cantoneseCount = AtomicInteger(10354)
        val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val worker = Thread {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                client.use { socket ->
                    val input = socket.getInputStream().buffered()
                    fun readLine(): String = buildString {
                        while (true) {
                            val b = input.read()
                            if (b < 0 || b == 10) break
                            if (b != 13) append(b.toChar())
                        }
                    }
                    readLine()
                    var contentLength = 0
                    while (true) {
                        val line = readLine()
                        if (line.isEmpty()) break
                        if (line.lowercase().startsWith("content-length:")) {
                            contentLength = line.substringAfter(':').trim().toInt()
                        }
                    }
                    val bodyBytes = ByteArray(contentLength)
                    var off = 0
                    while (off < contentLength) {
                        val n = input.read(bodyBytes, off, contentLength - off)
                        if (n <= 0) break
                        off += n
                    }
                    val form = bodyBytes.toString(Charsets.UTF_8).split('&').associate { pair ->
                        URLDecoder.decode(pair.substringBefore('='), "UTF-8") to
                            URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
                    }
                    val ver = form["VER"].orEmpty()
                    val cmd = form["CMD"].orEmpty()
                    val params = JSONObject(form["PARAMS"].orEmpty())
                    recorded += Triple(ver, cmd, params)

                    val responseJson = when (cmd) {
                        "GET_TAGS" -> JSONObject().put("Tags", JSONArray(listOf("国语", "粤语")))
                        "GET_PACGS" -> JSONObject()
                            .put("List", JSONArray((1..7).map { rankRow(it.toString()) }))
                            .put("Count", 7)
                        "GET_SONGS" -> {
                            val filter = params.optJSONObject("Filter") ?: JSONObject()
                            if (filter.length() == 0) {
                                JSONObject().put("Result", -1).put("Description", "请使用鸿蒙客户端.")
                            } else {
                                when (filter.optString("LanguageName")) {
                                    "国语" -> JSONObject()
                                        .put("List", JSONArray().put(JSONObject().put("SongNumber", "20051924")))
                                        .put("Page", JSONObject().put("RecordCount", 64060).put("PageCount", 65))
                                    "粤语" -> JSONObject()
                                        .put("List", JSONArray().put(JSONObject().put("SongName", "缺编号的首条歌曲")))
                                        .put("Page", JSONObject().put("RecordCount", cantoneseCount.get()).put("PageCount", 11))
                                    else -> JSONObject().put("List", JSONArray())
                                        .put("Page", JSONObject().put("RecordCount", 0).put("PageCount", 1))
                                }
                            }
                        }
                        else -> JSONObject()
                    }
                    val bytes = responseJson.toString().toByteArray(Charsets.UTF_8)
                    val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n" +
                        "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().use {
                        it.write(head.toByteArray(Charsets.US_ASCII))
                        it.write(bytes)
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val previous = IgebaApiClient.cloudUrlOverride
        try {
            IgebaApiClient.cloudUrlOverride = "http://127.0.0.1:${server.localPort}/cloud.php"
            val info = IgebaCatalogBootstrapper.checkRemoteCatalog()
            assertEquals(mapOf("国语" to 64060, "粤语" to 10354), info.languageCounts)
            val fingerprints = JSONArray(info.version)
            val cantonese = (0 until fingerprints.length())
                .map { fingerprints.getJSONArray(it) }
                .first { it.optString(0) == "粤语" }
            assertTrue(cantonese.isNull(1))
            assertEquals((1..7).map { it.toString() }, info.rankPackages.map { it.getString("RankId") })
            cantoneseCount.incrementAndGet()
            val updated = IgebaCatalogBootstrapper.checkRemoteCatalog()
            assertNotEquals(info.version, updated.version)
            assertEquals(mapOf("国语" to 64060, "粤语" to 10355), updated.languageCounts)

            val songPage = IgebaApiClient.songs(1, 1000, JSONObject().put("LanguageName", "国语"))
            assertEquals(65, songPage.getJSONObject("Page").getInt("PageCount"))

            val songRequests = recorded.filter { it.second == "GET_SONGS" }
            assertEquals(5, songRequests.size)
            assertTrue(songRequests.all { it.first == "6" })
            assertTrue(songRequests.none { (it.third.optJSONObject("Filter")?.length() ?: 0) == 0 })
            val pagedRequest = songRequests.last().third
            assertEquals("SongName", pagedRequest.getJSONArray("Order").getJSONObject(0).keys().next())
        } finally {
            IgebaApiClient.cloudUrlOverride = previous
            server.close()
            worker.join(3000)
        }
    }

    @Test fun cancelledCatalogRequestAbortsWithoutSendingOrRetrying() {
        val calls = AtomicInteger()
        assertThrows(java.io.InterruptedIOException::class.java) {
            IgebaApiClient.post("GET_TAGS", JSONObject(), isCancelled = {
                calls.incrementAndGet()
                true
            })
        }
        assertEquals(1, calls.get())
    }

    @Test fun rankPackageListRejectsIncompleteOrDuplicateRows() {
        val rows = JSONArray(listOf(rankRow("1"), rankRow("2")))
        assertThrows(IllegalStateException::class.java) {
            IgebaCatalogBootstrapper.readRankPackages(JSONObject().put("List", rows))
        }
        assertThrows(IllegalStateException::class.java) {
            IgebaCatalogBootstrapper.readRankPackages(JSONObject().put("List", rows).put("Count", 3))
        }
        assertThrows(IllegalStateException::class.java) {
            val duplicates = JSONArray(listOf(rankRow("1"), rankRow("1")))
            IgebaCatalogBootstrapper.readRankPackages(JSONObject().put("List", duplicates).put("Count", 2))
        }
    }

    private fun rankRow(id: String): JSONObject =
        JSONObject().put("RankId", id).put("RankTitle", "榜单 $id")

    @Test fun pageAllRejectsMissingPagingAndMissingLists() {
        val fullPage = page(1, 1, "1")
        for (key in listOf("Page", "List")) {
            val incomplete = JSONObject(fullPage.toString()).apply { remove(key) }
            assertThrows(IllegalStateException::class.java) { collectSongs(listOf(incomplete)) }
        }
        fullPage.getJSONObject("Page").remove("PageCount")
        assertThrows(IllegalStateException::class.java) { collectSongs(listOf(fullPage)) }
    }

    @Test fun pageAllRejectsTruncatedDuplicateOrChangingResults() {
        val first = page(2, 3, "1", "2")
        assertThrows(IllegalStateException::class.java) { collectSongs(listOf(first, page(2, 3))) }
        assertThrows(IllegalStateException::class.java) { collectSongs(listOf(first, page(2, 3, "2"))) }
        assertThrows(IllegalStateException::class.java) { collectSongs(listOf(first, page(2, 4, "3"))) }
        assertThrows(IllegalStateException::class.java) { collectSongs(listOf(page(1, 2, "1"))) }
        assertThrows(IllegalStateException::class.java) { collectSongs(listOf(page(1, 2, "1", "2")), expected = 3) }
        assertEquals(listOf("1", "2", "3"), collectSongs(listOf(first, page(2, 3, "3")), expected = 3))
        assertEquals(emptyList<String>(), collectSongs(listOf(page(0, 0)), expected = 0))
    }

    @Test fun pageAllSkipsUnnumberedSongsAndChecksTotalIncludingThoseRows() {
        val first = page(2, 5, "1", "")
        first.getJSONArray("List").put(JSONObject()).put(JSONObject().put("SongNumber", JSONObject.NULL))
        assertEquals(listOf("1", "2"), collectSongs(listOf(first, page(2, 5, "2"))))
        assertThrows(IllegalStateException::class.java) {
            collectSongs(listOf(first, page(2, 5, "1")))
        }
        assertThrows(IllegalStateException::class.java) {
            collectSongs(listOf(first, page(2, 5, "2", "3")))
        }
        assertThrows(IllegalStateException::class.java) {
            collectSongs(listOf(page(1, 2, "1", "").also {
                it.getJSONObject("Page").put("RecordCount", 3)
            }))
        }
        assertThrows(IllegalStateException::class.java) {
            collectSongs(listOf(page(1, 1, "")))
        }
    }

    @Test fun singlePagePlaylistCountMismatchRequiresPreviousMembershipOrConfirmedSubset() {
        val short = listOf(page(1, 3, "1", "2"))
        val same = confirmShortPlaylist(setOf("1", "2"))
        assertEquals(listOf("1", "2"), collectSongs(short, acceptShortCount = same))
        assertThrows(IllegalStateException::class.java) {
            collectSongs(short, acceptShortCount = confirmShortPlaylist(setOf("1", "3")))
        }
        assertThrows(IllegalStateException::class.java) {
            collectSongs(listOf(page(2, 3, "1"), page(2, 3, "2")), acceptShortCount = same)
        }

        val previous = setOf("1", "2", "3", "4", "5")
        val incomplete = listOf(page(1, 5, "1", "2", "3", "4"))
        val alternatePages = listOf(page(2, 5, "1", "2", "3"), page(2, 5, "4"))
        assertEquals(listOf("1", "2", "3", "4"), collectSongs(incomplete, acceptShortCount = confirmShortPlaylist(previous, alternatePages)))
        assertThrows(IllegalStateException::class.java) {
            val changed = listOf(page(2, 5, "1", "2", "3"), page(2, 5, "5"))
            collectSongs(incomplete, acceptShortCount = confirmShortPlaylist(previous, changed))
        }
        assertThrows(IllegalStateException::class.java) {
            val complete = listOf(page(2, 5, "1", "2", "3"), page(2, 5, "4", "5"))
            collectSongs(incomplete, acceptShortCount = confirmShortPlaylist(previous, complete))
        }
    }

    private fun confirmShortPlaylist(
        previous: Set<String>,
        alternate: List<JSONObject> = emptyList(),
    ): (Set<String>, Int, Int) -> Boolean = { ids, total, pages ->
        pages == 1 && IgebaCatalogBootstrapper.confirmShortPublicPlaylist(ids, total, previous, { false }) { page, size ->
            assertEquals(3, size)
            alternate[page - 1]
        }
    }

    @Test fun cancellationAndInstallationCannotBothWin() {
        val cancelled = CatalogUpdateRun()
        assertTrue(cancelled.cancel())
        assertTrue(cancelled.cancelled)
        assertThrows(java.io.InterruptedIOException::class.java) { cancelled.beginInstall() }

        val installing = CatalogUpdateRun()
        installing.beginInstall()
        assertTrue(installing.installing)
        assertFalse(installing.cancel())
        assertFalse(installing.cancelled)
    }

    private fun page(pages: Int, total: Int, vararg ids: String): JSONObject = JSONObject()
        .put("Page", JSONObject().put("PageCount", pages).put("RecordCount", total))
        .put("List", JSONArray(ids.map { JSONObject().put("SongNumber", it) }))

    private fun collectSongs(
        pages: List<JSONObject>,
        expected: Int? = null,
        acceptShortCount: ((Set<String>, Int, Int) -> Boolean)? = null,
    ): List<String> {
        val ids = mutableListOf<String>()
        IgebaCatalogBootstrapper.pageAll({ pages[it - 1] }, { false }, "SongNumber", expected, acceptShortCount) { row, index, _, _ ->
            assertEquals(ids.size, index)
            ids += row.getString("SongNumber")
        }
        return ids
    }
}
