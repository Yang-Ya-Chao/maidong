package com.local.ktv

import org.json.JSONArray
import java.io.File
import java.util.Locale

class SongLibrary {
    @JvmField val rootDir = AppPaths.songsDir
    @JvmField val importDir = AppPaths.importDir
    private val indexFile = AppPaths.catalogFile
    private val localSongs = mutableListOf<Song>()
    private val remoteSongs = mutableListOf<Song>()
    private val cloudSongs = mutableListOf<Song>()
    private val cloudCatalog = OpenListCatalog()
    @Volatile var openListScanError: String? = null

    fun loadCachedOpenList(config: OpenListConfig) {
        openListScanError = null
        val cached = cloudCatalog.resolve(config, cloudCatalog.cached(config), muse)
        synchronized(this) { cloudSongs.clear(); cloudSongs.addAll(cached) }
    }

    fun syncOpenList(config: OpenListConfig) {
        loadCachedOpenList(config)
        openListScanError = null
        if (config.server.isBlank()) return
        runCatching { cloudCatalog.scan(config, muse) }.onSuccess { songs ->
            synchronized(this) { cloudSongs.clear(); cloudSongs.addAll(songs) }
        }.onFailure { openListScanError = "网盘同步失败，已保留上次索引；请检查连接和目录权限" }
    }

    @Synchronized fun rememberOpenList(config: OpenListConfig, song: Song) {
        val saved = Song.fromJson(song.toJson())
        cloudSongs.removeAll { it.openListPath == saved.openListPath && it.openListServer == saved.openListServer }
        cloudSongs.add(saved)
        cloudCatalog.save(config, cloudSongs)
    }
    @Synchronized fun forgetOpenList(config: OpenListConfig, path: String) {
        cloudCatalog.remove(config, path)
        cloudSongs.removeAll { it.openListServer == config.server && it.openListPath == path }
    }

    /**
     * 当前曲库。i歌霸目录与 YC 全量索引共用同一契约，
     * 切换曲库 = 换一个实现（92 处 muse.xxx() 调用零改动）。
     */
    @JvmField @Volatile var muse: SongCatalog = IgebaCatalog()

    /** 曲库来源：i歌霸 / YC */
    @Volatile var catalogSource: String = CATALOG_SOURCE_IGEBA
        private set

    /** 应用上下文（供曲库实现构造用） */
    @Volatile var appContext: android.content.Context? = null

    /** YC 索引下载进度回调（0..100） */
    @Volatile var onCatalogProgress: ((Int) -> Unit)? = null

    fun createCatalog(source: String): SongCatalog {
        val context = appContext
        return if (source == CATALOG_SOURCE_YC && context != null) {
            YcIndexCatalog(context).also { catalog ->
                catalog.onProgress = { value -> onCatalogProgress?.invoke(value) }
            }
        } else {
            IgebaCatalog()
        }
    }

    /** 仅在新曲库打开成功后提交切换，启动时则先恢复已保存的选择。 */
    fun activateCatalog(source: String, catalog: SongCatalog): SongCatalog {
        val previous = muse
        muse = catalog
        catalogSource = if (catalog is YcIndexCatalog) source else CATALOG_SOURCE_IGEBA
        appContext?.getSharedPreferences(PREF_SOURCE, android.content.Context.MODE_PRIVATE)?.edit()
            ?.putString(KEY_SOURCE, catalogSource)?.apply()
        return previous
    }

    fun selectCatalogSource(source: String) {
        activateCatalog(source, createCatalog(source)).close()
    }
    /** 启动时恢复上次选择的曲库来源 */
    fun restoreCatalogSource(context: android.content.Context) {
        appContext = context.applicationContext
        val saved = context.applicationContext
            .getSharedPreferences(PREF_SOURCE, android.content.Context.MODE_PRIVATE)
            .getString(KEY_SOURCE, CATALOG_SOURCE_IGEBA) ?: CATALOG_SOURCE_IGEBA
        if (saved == CATALOG_SOURCE_YC) selectCatalogSource(CATALOG_SOURCE_YC)
    }

    fun ensureDirs() {
        rootDir.mkdirs()
        importDir.mkdirs()
        indexFile.parentFile?.mkdirs()
    }

    fun catalogFile(): File = indexFile

    @Synchronized fun scanLocal(): List<Song> {
        ensureDirs()
        localSongs.clear()
        val files = mutableListOf<File>()
        scanDir(rootDir, files)
        scanDir(importDir, files)
        scanDir(AppPaths.cloudSongsDir, files)
        SongStorage.usbScanError = null
        if (SongStorage.includeUsb) {
            runCatching {
                val usbFiles = SongStorage.usbMedia().mapNotNull { (it as? SongStorage.FileMedia)?.file }
                files += usbFiles
            }.onFailure {
                SongStorage.usbScanError = it.message ?: "U盘歌曲扫描失败"
                android.util.Log.w("SongLibrary", "U盘歌曲扫描失败", it)
            }
        }
        localSongs += LocalSongResolver.resolve(files, muse::songsByFilenames, muse::songsByNumbers)
        localSongs.filter { it.sourceSongNumber.isNullOrBlank() }.forEach { song ->
            val text = "${song.title.orEmpty()} ${song.singer.orEmpty()}"
            song.pinyin = IgebaCatalogBootstrapper.initials(text)
            song.pinyinFull = IgebaCatalogBootstrapper.fullPinyin(text)
        }
        localSongs.sortBy { it.title.orEmpty().lowercase(Locale.ROOT) }
        return localSongs.toList()
    }

    @Synchronized fun loadCachedRemote(): List<Song> {
        remoteSongs.clear()
        runCatching {
            if (indexFile.exists()) {
                val array = JSONArray(indexFile.readText())
                repeat(array.length()) {
                    val song = Song.remote(array.getJSONObject(it))
                    if (!song.sourceSongNumber.isNullOrBlank()) {
                        song.downloadUrl = null; song.videoUrl = null
                        song.originalUrl = null; song.accompanyUrl = null; song.lyricUrl = null
                        remoteSongs += song
                    }
                }
                val cleaned = JSONArray().apply { remoteSongs.forEach { put(it.toJson()) } }
                indexFile.writeText(cleaned.toString(2))
            }
        }
        return remoteSongs.toList()
    }

    @Synchronized fun saveRemote(array: JSONArray) {
        ensureDirs()
        indexFile.writeText(array.toString(2))
        loadCachedRemote()
    }

    @Synchronized fun clearRemoteCache(): Boolean {
        remoteSongs.clear()
        return indexFile.exists() && indexFile.delete()
    }

    @Synchronized fun allSongs(): List<Song> = (localSongs + cloudSongs + remoteSongs).distinctBy { KtvStore.stableId(it) }

    internal fun localCatalogNumbers(): Set<String> =
        allSongs().asSequence().filter { it.hasLocalFile() || it.isOpenList() }
            .mapNotNull { it.sourceSongNumber?.takeIf(String::isNotBlank) }.toSet()

    internal fun attachLocalPaths(songs: List<Song>): List<Song> {
        if (songs.isEmpty()) return songs
        val snapshot = synchronized(this) { (localSongs + cloudSongs).distinctBy { KtvStore.stableId(it) } }
        return attachPaths(songs, snapshot)
    }

    companion object {
        /** 曲库来源标识 */
        const val CATALOG_SOURCE_IGEBA = "igeba"
        const val CATALOG_SOURCE_YC = "yc"

        private const val PREF_SOURCE = "ktv_catalog_source"
        private const val KEY_SOURCE = "catalog_source"

        internal fun attachPaths(songs: List<Song>, sources: List<Song>): List<Song> {
            if (songs.isEmpty() || sources.isEmpty()) return songs
            val byNumber = sources.filter { !it.sourceSongNumber.isNullOrBlank() }
                .groupBy { it.sourceSongNumber!! }
            songs.forEach { song ->
                // YC 曲库编号与 i歌霸编号是两个命名空间，数字可能撞号，禁止跨库挂本地文件
                if (song.id?.startsWith("${YcCatalogIds.PREFIX}:") == true) return@forEach
                val copies = byNumber[song.sourceSongNumber] ?: return@forEach
                val localCopy = copies.firstOrNull { it.hasLocalFile() }
                val openListCopy = copies.firstOrNull { it.isOpenList() }
                if (localCopy != null) {
                    song.path = localCopy.path
                }
                if (openListCopy != null) {
                    song.openListServer = openListCopy.openListServer
                    song.openListPath = openListCopy.openListPath
                }
            }
            return songs
        }
    }

    internal fun search(query: String, offset: Int, limit: Int, language: String? = null,
                        singerOnly: Boolean = false, localFirst: Boolean = false): SongSearch.Page {
        val snapshot = synchronized(this) { (localSongs + cloudSongs).distinctBy { KtvStore.stableId(it) } }
        val available = muse.isAvailable()
        // 已按目录编号识别的文件由目录结果返回，避免重复；保留其本地/网盘播放路径。
        val imported = snapshot.filter {
            (!available || it.sourceSongNumber.isNullOrBlank()) &&
                SongSearch.matches(it, query, language, singerOnly)
        }
        val count = if (!available) 0 else if (singerOnly) muse.searchSongsBySingerKeywordCount(query)
            else muse.searchSongCount(query, language)
        if (localFirst) {
            val numbers = snapshot.asSequence().filter { it.hasLocalFile() || it.isOpenList() }
                .mapNotNull { it.sourceSongNumber?.takeIf(String::isNotBlank) }.toSet()
            val localCatalog = if (!available || numbers.isEmpty()) emptyList() else
                attachLocalPaths(muse.phoneSearchSongs(query, singerOnly, 0, numbers.size, numbers, true))
            return SongSearch.localFirstPage(imported, localCatalog, count - localCatalog.size, offset, limit,
                { it.hasLocalFile() || it.isOpenList() }) { from, size ->
                attachLocalPaths(muse.phoneSearchSongs(query, singerOnly, from, size, numbers, false))
            }
        }
        return SongSearch.page(imported, count, offset, limit) { from, size ->
            attachLocalPaths(if (singerOnly) muse.searchSongsBySingerKeyword(query, from, size)
                else muse.searchSongs(query, from, size, language))
        }
    }

    fun categories(): List<String> = linkedSetOf("全部").apply {
        allSongs().forEach { add(it.category?.takeIf(String::isNotEmpty) ?: "其他") }
    }.toList()

    fun languages(): List<String> = linkedSetOf("全部").apply {
        allSongs().forEach { add(it.language?.takeIf(String::isNotEmpty) ?: "其他") }
    }.toList()

    fun singers(): List<String> = linkedSetOf<String>().apply {
        allSongs().forEach { add(it.singer?.takeIf(String::isNotEmpty) ?: "未知歌手") }
    }.toList()

    fun targetFor(song: Song): File {
        val clean = "${song.singer}-${song.title}".replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val raw = song.downloadUrl.orEmpty()
        val dot = raw.lastIndexOf('.')
        val query = raw.indexOf('?', dot.coerceAtLeast(0))
        val candidate = if (dot >= 0) raw.substring(dot, if (query > dot) query else raw.length) else ".mp4"
        val extension = candidate.takeIf { it.length <= 8 && '/' !in it } ?: ".mp4"
        return File(rootDir, clean + extension)
    }

    private fun scanDir(dir: File, files: MutableList<File>, visited: MutableSet<String> = HashSet()) {
        val canonical = runCatching { dir.canonicalPath }.getOrNull() ?: return
        if (!visited.add(canonical)) return
        dir.listFiles().orEmpty().forEach { file ->
            when {
                file.isDirectory -> scanDir(file, files, visited)
                isMedia(file.name) -> files += file
            }
        }
    }

    private fun isMedia(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return OpenListPaths.media(lower)
    }
}
