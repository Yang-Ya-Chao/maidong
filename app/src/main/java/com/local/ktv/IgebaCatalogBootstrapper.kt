package com.local.ktv

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InterruptedIOException
import java.util.Locale

/** 目录更新按语种分片读取公开接口，失败时保留上一份 i歌霸快照。 */
object IgebaCatalogBootstrapper {
    const val CATALOG_UPDATE_SUPPORTED = true
    val manifestUrl: String get() = IgebaApiClient.CLOUD_URL
    private const val SIZE = 1000
    private val chars by lazy { JSONObject(CatalogAssets.pinyinChars()) }

    internal data class RemoteCatalogInfo(
        val version: String,
        val languageCounts: Map<String, Int>,
        val rankPackages: List<JSONObject>,
    )

    internal fun checkRemoteCatalog(isCancelled: () -> Boolean = { false }): RemoteCatalogInfo {
        val languages = IgebaApiClient.tags(1, 1, 2, isCancelled).distinct()
        require(languages.isNotEmpty()) { "未获取到曲库语种目录" }
        val counts = linkedMapOf<String, Int>()
        val fingerprints = sortedMapOf<String, JSONArray>()
        for (language in languages) {
            val filter = JSONObject().put("LanguageName", language)
            val page = readPage(IgebaApiClient.songs(1, 1, filter, isCancelled), 1)
            check(page.rows.length() == minOf(page.total, 1)) { "语种目录响应不完整：$language" }
            val head = if (page.total == 0) "" else songNumber(page.rows.getJSONObject(0))
            counts[language] = page.total
            fingerprints[language] = JSONArray().put(language).put(head ?: JSONObject.NULL).put(page.total)
        }
        check(counts.values.any { it > 0 }) { "远端曲库列表为空" }
        val ranks = readRankPackages(IgebaApiClient.packages(4, 1, SIZE, isCancelled))
        val rankStamp = JSONArray()
        for (rank in ranks) {
            rankStamp.put(JSONArray().put(rowId(rank, "RankId")).put(rank.optString("RankTitle")))
        }
        return RemoteCatalogInfo(JSONArray(fingerprints.values).put(rankStamp).toString(), counts, ranks)
    }

    fun checkRemoteVersion(): String = checkRemoteCatalog().version

    fun fetchRemoteVersion(): String? = runCatching { checkRemoteVersion() }.getOrNull()
    fun getLocalDbVersion(): String? {
        CatalogAssets.install()
        return metadata(AppPaths.databaseFile, "remote_version")
    }
    private fun metadata(file: File, key: String): String? {
        if (!file.isFile) return null
        val db = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        return try {
            db.rawQuery("SELECT value FROM meta WHERE key=?", arrayOf(key)).use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } finally { db.close() }
    }

    fun download(onProgress: (Int) -> Unit): Result<File> = download(onProgress, null)

    @Synchronized
    internal fun download(
        onProgress: (Int) -> Unit,
        prechecked: RemoteCatalogInfo? = null,
        isCancelled: () -> Boolean = { false },
        onBeforeReplace: () -> Unit = {},
        onAfterReplace: () -> Unit = {},
    ): Result<File> = runCatching {
        checkNotCancelled(isCancelled)
        if (!AppPaths.databaseFile.isFile) {
            CatalogAssets.install(); onProgress(100); return@runCatching AppPaths.databaseFile
        }
        var lastProgress = -1
        fun report(value: Int) {
            val clamped = value.coerceIn(0, 100)
            if (clamped != lastProgress) {
                lastProgress = clamped
                onProgress(clamped)
            }
        }
        val info = prechecked ?: checkRemoteCatalog(isCancelled)
        report(1)
        val target = AppPaths.databaseFile
        val temporary = File(target.parentFile, "igeba_catalog.sync")
        fun cleanupTemporaryFiles() {
            temporary.delete()
            listOf("-journal", "-wal", "-shm").forEach { suffix ->
                File(temporary.parentFile, temporary.name + suffix).delete()
            }
        }
        cleanupTemporaryFiles()
        try {
            val db = SQLiteDatabase.openOrCreateDatabase(temporary, null)
            try {
                runCatching { db.execSQL("PRAGMA temp_store=MEMORY") }
                schema(db)
                val singerNames = linkedMapOf<String, String>()
                db.beginTransaction()
                try {
                    var songOrder = 0
                    val languageCount = info.languageCounts.size
                    info.languageCounts.entries.forEachIndexed { langIndex, (language, expectedCount) ->
                        val filter = JSONObject().put("LanguageName", language)
                        pageAll(
                            request = { page -> IgebaApiClient.songs(page, SIZE, filter, isCancelled) },
                            isCancelled = isCancelled,
                            key = "SongNumber",
                            expectedCount = expectedCount,
                        ) { row, _, page, pages ->
                            putSong(db, row, songOrder++)
                            val fraction = (langIndex + page.toDouble() / pages) / languageCount
                            report((fraction * 55.0).toInt().coerceIn(1, 55))
                        }
                    }
                    report(55)
                    pageAll({ page -> IgebaApiClient.packages(1, page, SIZE, isCancelled) }, isCancelled, "SingerId") { row, index, _, _ ->
                        val name = row.optString("SingerName")
                        val mark = row.optString("Mark")
                        val number = row.getString("SingerId")
                        singerNames[name] = number
                        insert(db, "source_singers", ContentValues().apply {
                            put("number", number); put("name", name)
                            put("region", listOf("大陆","港台","日韩","欧美").firstOrNull { it in mark } ?: "其他")
                            put("type", when { "男" in mark -> "男"; "女" in mark -> "女"; else -> "组合" })
                            put("pinyin", initials(name)); put("pinyin_full", fullPinyin(name))
                            put("image_url", row.optString("MidPicture").ifBlank { row.optString("SmallPicture") })
                            put("sort_no", index)
                        })
                    }
                    report(60)
                    val packages = mutableListOf<Pair<Int, JSONObject>>()
                    pageAll({ page -> IgebaApiClient.packages(3, page, SIZE, isCancelled) }, isCancelled, "PlayId") { row, _, _, _ ->
                        packages += 3 to row
                    }
                    info.rankPackages.forEach { packages += 4 to it }
                    packages.forEachIndexed { index, (type, row) ->
                        val number = row.getString(if (type == 3) "PlayId" else "RankId")
                        var count = 0
                        val filter = JSONObject().put("Package", JSONObject().put("Type", type).put("Id", number))
                        val acceptShortCount: ((Set<String>, Int, Int) -> Boolean)? = if (type == 3) {
                            { ids, total, pages ->
                                pages == 1 && confirmShortPublicPlaylist(
                                    ids,
                                    total,
                                    previousPlaylistSongs(target, number),
                                    isCancelled,
                                ) { page, size -> IgebaApiClient.songs(page, size, filter, isCancelled) }
                            }
                        } else null
                        pageAll(
                            request = { page -> IgebaApiClient.songs(page, SIZE, filter, isCancelled) },
                            isCancelled = isCancelled,
                            key = "SongNumber",
                            acceptShortCount = acceptShortCount,
                        ) { song, order, _, _ ->
                            putSong(db, song, 1_000_000 + index * SIZE + order)
                            insert(db, "source_playlist_songs", ContentValues().apply {
                                put("playlist_number",number); put("package_type",type)
                                put("song_number",song.getString("SongNumber")); put("sort_no",order)
                            })
                            count++
                        }
                        insert(db,"source_playlists",ContentValues().apply {
                            put("number",number); put("package_type",type)
                            put("name",row.optString(if(type==3) "PlayTitle" else "RankTitle"))
                            put("picture",row.optString("Picture")); put("description",row.optString("Description"))
                            put("sort_no",index); put("song_count",count)
                        })
                        report(60 + (index + 1) * 30 / packages.size.coerceAtLeast(1))
                    }
                    checkNotCancelled(isCancelled)
                    db.rawQuery("SELECT number,singer FROM source_songs",null).use { c ->
                        while(c.moveToNext()) {
                            checkNotCancelled(isCancelled)
                            val name=c.getString(1)
                            (listOf(name) + name.split(Regex("[/、&]+"))).distinct().forEach { part ->
                                singerNames[part.trim()]?.let { id -> insert(db,"source_singer_songs",ContentValues().apply {
                                    put("singer_number",id); put("song_number",c.getString(0))
                                }) }
                            }
                        }
                    }
                    insert(db,"meta",ContentValues().apply { put("key","provider"); put("value","igeba") })
                    insert(db,"meta",ContentValues().apply { put("key","schema_version"); put("value","1") })
                    insert(db,"meta",ContentValues().apply { put("key","remote_version"); put("value",info.version) })
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                checkNotCancelled(isCancelled)
                db.rawQuery("PRAGMA integrity_check", null).use {
                    check(it.moveToFirst() && it.getString(0) == "ok") { "新目录校验失败" }
                }
            } finally {
                db.close()
            }

            report(95)
            synchronized(CatalogAssets) {
                checkNotCancelled(isCancelled)
                onBeforeReplace()
                val backup = CatalogAssets.catalogBackupFile
                check(!backup.exists() || backup.delete()) { "无法清理上次更新的备份" }
                check(target.renameTo(backup)) { "无法暂存上一份曲库" }
                try {
                    check(temporary.renameTo(target)) { "无法安装新曲库" }
                    onAfterReplace()
                } catch (error: Throwable) {
                    check(backup.renameTo(target)) { "无法恢复原曲库，备份仍保留：${backup.name}" }
                    throw error
                }
                backup.delete()
            }
        } finally {
            cleanupTemporaryFiles()
        }
        report(100)
        target
    }

    private fun previousPlaylistSongs(file: File, number: String): Set<String> =
        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery(
                "SELECT song_number FROM source_playlist_songs WHERE package_type = 3 AND playlist_number = ?",
                arrayOf(number),
            ).use { cursor ->
                buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
        }

    internal fun confirmShortPublicPlaylist(
        ids: Set<String>,
        total: Int,
        previous: Set<String>,
        isCancelled: () -> Boolean,
        request: (page: Int, size: Int) -> JSONObject,
    ): Boolean {
        if (previous == ids) return true
        if (previous.size != total || !previous.containsAll(ids)) return false

        // 复核至少读取两页，并避免让上游多报的一首单独占据空的末页。
        val size = (minOf(total - 2, 100) downTo 2).firstOrNull { (total - 1) % it != 0 } ?: return false
        val confirmed = pageAll(
            request = { page -> request(page, size) },
            isCancelled = isCancelled,
            key = "SongNumber",
            expectedCount = total,
            acceptShortCount = { found, _, pages -> pages > 1 && found == ids },
        ) { _, _, _, _ -> }
        return confirmed == ids
    }

    // GET_PACGS 的榜单目录忽略分页参数，一次返回完整 List 与 Count。
    internal fun readRankPackages(response: JSONObject): List<JSONObject> {
        val rows = response.optJSONArray("List")
        val count = response.optInt("Count", -1)
        check(rows != null && count == rows.length()) { "上游榜单目录缺少列表或数量不符" }
        val seen = hashSetOf<String>()
        return List(count) { index ->
            val row = rows.getJSONObject(index)
            check(seen.add(rowId(row, "RankId"))) { "上游榜单目录存在重复编号" }
            row
        }
    }

    private data class CatalogPage(val rows: JSONArray, val pages: Int, val total: Int)

    private fun readPage(response: JSONObject, page: Int): CatalogPage {
        val paging = response.optJSONObject("Page")
        val rows = response.optJSONArray("List")
        check(paging != null && rows != null) { "曲库第 $page 页缺少列表或分页信息" }
        val total = paging.optInt("RecordCount", -1)
        val pages = paging.optInt("PageCount", -1)
        check(total >= 0 && (if (total == 0) pages in 0..1 else pages in 1..total)) {
            "曲库第 $page 页的分页信息无效"
        }
        check(paging.optInt("PageNo", page) == page) { "曲库返回了错误的页码" }
        return CatalogPage(rows, pages.coerceAtLeast(1), total)
    }

    private fun songNumber(row: JSONObject): String? =
        row.optString("SongNumber").takeIf { !row.isNull("SongNumber") && it.isNotBlank() }

    private fun rowId(row: JSONObject, key: String): String {
        val id = row.optString(key)
        check(!row.isNull(key) && id.isNotBlank()) { "曲库条目缺少编号：$key" }
        return id
    }

    internal fun pageAll(
        request: (Int) -> JSONObject,
        isCancelled: () -> Boolean,
        key: String,
        expectedCount: Int? = null,
        acceptShortCount: ((Set<String>, Int, Int) -> Boolean)? = null,
        consume: (JSONObject, Int, Int, Int) -> Unit,
    ): Set<String> {
        checkNotCancelled(isCancelled)
        val first = readPage(request(1), 1)
        check(expectedCount == null || expectedCount == first.total) { "曲库检查后已变化，请重新更新" }
        val seen = hashSetOf<String>()
        var received = 0
        for (page in 1..first.pages) {
            checkNotCancelled(isCancelled)
            val result = if (page == 1) first else readPage(request(page), page)
            check(result.pages == first.pages && result.total == first.total) { "曲库分页数据已变化，请重新更新" }
            check(result.rows.length() > 0 || first.total == 0) { "曲库第 $page 页意外为空" }
            repeat(result.rows.length()) { index ->
                checkNotCancelled(isCancelled)
                val row = result.rows.getJSONObject(index)
                received++
                check(received <= first.total) { "曲库分页条目数超出声明数量" }
                // 缺少编号的歌曲无法入库，但仍占用上游分页中的一个位置。
                val id = if (key == "SongNumber") songNumber(row) ?: return@repeat else rowId(row, key)
                check(seen.add(id)) { "曲库第 $page 页存在重复条目" }
                consume(row, seen.size - 1, page, first.pages)
            }
            if (page < first.pages) Thread.sleep(30)
        }
        check(first.total == 0 || seen.isNotEmpty()) { "上游曲库列表没有有效编号" }
        val confirmedShortCount = received == seen.size && first.total - received == 1 &&
            acceptShortCount?.invoke(seen, first.total, first.pages) == true
        check(received == first.total || confirmedShortCount) {
            "曲库分页条目数不完整：实际 $received，应有 ${first.total}"
        }
        return seen
    }

    private fun checkNotCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw InterruptedIOException("已取消曲库更新")
    }

    private fun insert(db: SQLiteDatabase, table: String, values: ContentValues) {
        db.insertWithOnConflict(table,null,values,SQLiteDatabase.CONFLICT_IGNORE)
    }
    internal fun fullPinyin(name: String): String = name.map { chars.optString(it.toString(),it.toString()) }.joinToString("").uppercase(Locale.ROOT)
    internal fun initials(name: String): String = name.map { chars.optString(it.toString(),it.toString()).take(1) }.joinToString("").uppercase(Locale.ROOT)
    private fun putSong(db: SQLiteDatabase, row: JSONObject, order: Int) {
        val name=row.optString("SongName")
        insert(db,"source_songs",ContentValues().apply {
            put("number",row.getString("SongNumber")); put("name",name); put("singer",row.optString("SingerName"))
            put("language",row.optString("LanguageName")); put("filename",row.optString("FileName"))
            put("version",row.optString("Version")); put("duration",row.optInt("Duration"))
            put("voice_channel",row.optInt("VoiceChannel")); put("pinyin",initials(name)); put("pinyin_full",fullPinyin(name))
            put("name_len",name.count { it.isLetterOrDigit() }); put("sort_no",order); put("album",row.optString("Album"))
        })
    }
    private fun schema(db: SQLiteDatabase) {
        listOf(
            "CREATE TABLE source_songs(number TEXT PRIMARY KEY,name TEXT NOT NULL,singer TEXT NOT NULL,language TEXT NOT NULL,filename TEXT NOT NULL,version TEXT NOT NULL,duration INTEGER NOT NULL,voice_channel INTEGER NOT NULL,pinyin TEXT NOT NULL,pinyin_full TEXT NOT NULL,name_len INTEGER NOT NULL,sort_no INTEGER NOT NULL,album TEXT NOT NULL)",
            "CREATE TABLE source_singers(number TEXT PRIMARY KEY,name TEXT NOT NULL,region TEXT NOT NULL,type TEXT NOT NULL,pinyin TEXT NOT NULL,pinyin_full TEXT NOT NULL,image_url TEXT NOT NULL,sort_no INTEGER NOT NULL)",
            "CREATE TABLE source_playlists(number TEXT NOT NULL,package_type INTEGER NOT NULL,name TEXT NOT NULL,picture TEXT NOT NULL,description TEXT NOT NULL,sort_no INTEGER NOT NULL,song_count INTEGER NOT NULL,PRIMARY KEY(number,package_type))",
            "CREATE TABLE source_playlist_songs(playlist_number TEXT NOT NULL,package_type INTEGER NOT NULL,song_number TEXT NOT NULL,sort_no INTEGER NOT NULL,PRIMARY KEY(playlist_number,package_type,song_number))",
            "CREATE TABLE source_singer_songs(singer_number TEXT NOT NULL,song_number TEXT NOT NULL,PRIMARY KEY(singer_number,song_number))",
            "CREATE TABLE meta(key TEXT PRIMARY KEY,value TEXT NOT NULL)",
            "CREATE INDEX song_name ON source_songs(name)",
            "CREATE INDEX singer_name ON source_singers(name)",
            "CREATE INDEX singer_song ON source_singer_songs(song_number)",
            "CREATE INDEX song_order ON source_songs(sort_no)",
            "CREATE INDEX song_language ON source_songs(language,sort_no)",
            "CREATE INDEX song_length ON source_songs(name_len,sort_no)",
            "CREATE INDEX song_filename ON source_songs(filename)",
            "CREATE INDEX playlist_song ON source_playlist_songs(song_number,package_type)"
        ).forEach(db::execSQL)
    }
}

internal class CatalogUpdateRun {
    private enum class Phase { FETCHING, CANCELLED, INSTALLING }

    @Volatile private var phase = Phase.FETCHING
    val cancelled: Boolean get() = phase == Phase.CANCELLED
    val installing: Boolean get() = phase == Phase.INSTALLING

    @Synchronized
    fun cancel(): Boolean {
        if (phase != Phase.FETCHING) return false
        phase = Phase.CANCELLED
        return true
    }

    @Synchronized
    fun beginInstall() {
        if (cancelled) throw InterruptedIOException("已取消曲库更新")
        phase = Phase.INSTALLING
    }
}
