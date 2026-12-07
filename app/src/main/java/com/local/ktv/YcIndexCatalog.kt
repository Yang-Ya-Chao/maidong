package com.local.ktv

import android.content.Context
import android.util.Log
import com.local.ktv.player.YcDataSourceFactory
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/*
 * 麦动 KTV（https://gitee.com/yangyachao-X/maidong-ktv）衍生贡献
 * YC 曲库 / YC 在线解密播放模块 —— 由 by耗子 提供
 * 原作者：麦动开发者（抖音@杨家三郎）
 * 本衍生版本遵循仓库根目录《麦动 App 软件许可及非商用协议》。
 */

/**
 * YC 曲库实现：服务端下发的全量索引（song_index_{version}.cache）+ 内存倒排查询。
 *
 * 与 i歌霸 SQLite 曲库的区别：
 *  - i歌霸：6 列 LIKE 全表扫，30 万首会卡
 *  - YC：索引一次载入内存（约 50MB，需 largeHeap），所有查询走倒排表，毫秒级
 *
 * 索引由服务端 indexgen 生成，客户端只下载 + 读入 + 查询。
 */
class YcIndexCatalog(private val context: Context) : SongCatalog {

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "yc-catalog-io").apply { isDaemon = true } }

    @Volatile private var idx: YcSongIndex.Idx? = null
    @Volatile private var version: String = ""
    @Volatile private var ready = false

    /** 索引下载进度回调（0..1），供 UI 展示 */
    @Volatile var onProgress: ((Int) -> Unit)? = null

    override fun open(): Boolean {
        if (ready) return true
        // 服务端索引直链已强制鉴权：未登录 YC 账号不允许拉索引
        if (!YcAccount.loggedIn) {
            Log.w(TAG, "未登录 YC 账号，拒绝拉取曲库索引")
            return false
        }
        val ver = YcAccount.songDbVersion()
        if (ver.isEmpty()) {
            Log.w(TAG, "无法获取曲库版本")
            return false
        }
        version = ver
        val cache = YcSongIndex.cacheFile(context, ver)
        // 缓存不存在则先下载；已存在则直接载入
        if (!cache.isFile || !YcSongIndex.validateCacheFile(cache)) {
            if (!downloadIndex(ver, cache)) return false
        }
        val loaded = YcSongIndex.load(context, ver) ?: return false
        idx = loaded
        ready = true
        Log.i(TAG, "YC 曲库就绪：${loaded.songCount}首")
        return true
    }

    override fun close() {
        ready = false
        idx = null
    }

    /** 强制重新下载索引并载入（手动更新曲库） */
    fun refresh(): Boolean {
        if (!YcAccount.loggedIn) {
            Log.w(TAG, "未登录 YC 账号，拒绝更新曲库索引")
            return false
        }
        ready = false
        idx = null
        YcSongIndex.invalidate(context)
        return open()
    }

    override fun isAvailable(): Boolean = ready && idx != null

    override fun dbFile(): File = YcSongIndex.cacheFile(context, version)

    override fun songCount(): Int = idx?.songCount ?: 0

    override fun singerCount(): Int = idx?.singerRows?.size ?: 0

    // ---------------- 索引下载 ----------------

    /** 下载索引缓存（先写 .tmp 再改名，避免半截文件被当成完整缓存） */
    private fun downloadIndex(ver: String, target: File): Boolean {
        val url = YcAccount.songIndexUrl()
        if (url.isEmpty()) {
            Log.w(TAG, "未取到索引直链")
            return false
        }
        val tmp = File(target.parentFile, target.name + ".tmp")
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 120_000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("User-Agent", YcDataSourceFactory.USER_AGENT)
            }
            val total = conn.contentLengthLong
            var downloaded = 0L
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(1 shl 18)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        if (total > 0) onProgress?.invoke(((downloaded * 100) / total).toInt().coerceAtMost(99))
                    }
                }
            }
            conn.disconnect()
            if (!YcSongIndex.validateCacheFile(tmp)) {
                tmp.delete()
                Log.w(TAG, "下载的索引文件校验失败")
                return false
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            onProgress?.invoke(100)
            true
        } catch (e: Exception) {
            tmp.delete()
            Log.w(TAG, "索引下载失败: ${e.message}")
            false
        }
    }

    // ---------------- 查询 ----------------

    private fun requireIdx(): YcSongIndex.Idx? = idx

    override fun searchSongs(keyword: String?, offset: Int, limit: Int, language: String?): MutableList<Song> {
        val i = requireIdx() ?: return mutableListOf()
        val lang = if (language.isNullOrBlank() || language == "全部") "" else language
        val hits = YcSongIndex.searchIds(i, keyword.orEmpty(), lang, i.songCount)
        return slice(i, hits, offset, limit)
    }

    override fun searchSongCount(keyword: String?, language: String?): Int {
        val i = requireIdx() ?: return 0
        val lang = if (language.isNullOrBlank() || language == "全部") "" else language
        return YcSongIndex.searchIds(i, keyword.orEmpty(), lang, i.songCount).size
    }

    override fun searchSongsBySingerKeyword(keyword: String?, offset: Int, limit: Int): MutableList<Song> =
        songsBySingerName(keyword.orEmpty(), offset, limit)

    override fun searchSongsBySingerKeywordCount(keyword: String?): Int =
        countSongsBySingerName(keyword.orEmpty())

    override fun phoneSearchSongs(keyword: String, singerOnly: Boolean, offset: Int, limit: Int,
                                  localNumbers: Set<String>, localOnly: Boolean): MutableList<Song> {
        val i = requireIdx() ?: return mutableListOf()
        // YC 远端曲库没有本地文件概念，localNumbers/localOnly 直接忽略
        val spec = YcSongIndex.QuerySpec(
            keyword = keyword,
            searchMode = if (singerOnly) "singer" else "song",
        )
        val hits = YcSongIndex.queryIds(i, spec)
        return slice(i, hits, offset, limit)
    }

    override fun hdSongs(offset: Int, limit: Int): MutableList<Song> {
        val i = requireIdx() ?: return mutableListOf()
        return slice(i, topRange(i.songCount, offset, limit), 0, limit)
    }

    override fun quickSongs(limit: Int): MutableList<Song> = hotSongs(0, limit)

    override fun hotSongs(offset: Int, limit: Int, localNumbers: Set<String>): MutableList<Song> {
        val i = requireIdx() ?: return mutableListOf()
        return slice(i, topRange(i.songCount, offset, limit), 0, limit)
    }

    override fun songsByLanguage(language: String?, offset: Int, limit: Int): MutableList<Song> {
        val i = requireIdx() ?: return mutableListOf()
        val lang = if (language.isNullOrBlank() || language == "全部") "" else language
        val hits = YcSongIndex.queryIds(i, YcSongIndex.QuerySpec(language = lang))
        return slice(i, hits, offset, limit)
    }

    override fun countByLanguage(language: String?): Int {
        val i = requireIdx() ?: return 0
        val lang = if (language.isNullOrBlank() || language == "全部") "" else language
        return YcSongIndex.queryIds(i, YcSongIndex.QuerySpec(language = lang)).size
    }

    override fun songsByWordCount(wordCount: Int, offset: Int, limit: Int): MutableList<Song> {
        val i = requireIdx() ?: return mutableListOf()
        val out = ArrayList<Song>(limit)
        var skipped = 0
        for (k in 0 until i.songCount) {
            if (wordCount > 0 && wordCount < 6 && i.titles[k].length != wordCount) continue
            if (wordCount >= 6 && i.titles[k].length < 6) continue
            if (skipped < offset) { skipped++; continue }
            out.add(i.song(k))
            if (out.size >= limit) break
        }
        return out
    }

    override fun countByWordCount(wordCount: Int): Int {
        val i = requireIdx() ?: return 0
        var n = 0
        for (k in 0 until i.songCount) {
            if (wordCount > 0 && wordCount < 6 && i.titles[k].length != wordCount) continue
            if (wordCount >= 6 && i.titles[k].length < 6) continue
            n++
        }
        return n
    }

    override fun languages(): MutableList<String> {
        val i = requireIdx() ?: return mutableListOf()
        return YcSongIndex.languages(i).toMutableList()
    }

    // ---------------- 歌手 ----------------

    override fun singers(area: String?, type: String?, offset: Int, limit: Int): MutableList<Array<String?>> =
        searchSingers("", area, type, offset, limit)

    override fun searchSingers(keyword: String?, area: String?, type: String?, offset: Int, limit: Int): MutableList<Array<String?>> {
        val i = requireIdx() ?: return mutableListOf()
        val kw = keyword.orEmpty().trim().lowercase()
        val regions = regionSet(area)
        val wantGender = genderKey(type)
        val rows = i.singerRows
        val out = ArrayList<Array<String?>>()
        var skipped = 0
        for (r in rows) {
            if (kw.isNotEmpty() && !r.name.lowercase().contains(kw) && !r.py.contains(kw)) continue
            if (regions != null && r.region !in regions) continue
            if (wantGender >= 0 && r.gender != wantGender) continue
            if (skipped < offset) { skipped++; continue }
            out.add(arrayOf(
                YcCatalogIds.singerId(r.id),
                r.name,
                genderLabel(r.gender),
                r.region,
                "0",
                SingerPortraitStore.imageFor(r.name) ?: r.photoUrl,
            ))
            if (out.size >= limit) break
        }
        return out
    }

    override fun singerCount(area: String?, type: String?): Int = searchSingerCount("", area, type)

    override fun searchSingerCount(keyword: String?, area: String?, type: String?): Int {
        val i = requireIdx() ?: return 0
        val kw = keyword.orEmpty().trim().lowercase()
        val regions = regionSet(area)
        val wantGender = genderKey(type)
        var n = 0
        for (r in i.singerRows) {
            if (kw.isNotEmpty() && !r.name.lowercase().contains(kw) && !r.py.contains(kw)) continue
            if (regions != null && r.region !in regions) continue
            if (wantGender >= 0 && r.gender != wantGender) continue
            n++
        }
        return n
    }

    /**
     * UI 传入的地区 → YC singers.region 取值集合；null 表示不限。
     * YC 库 region 只有 大陆/港台/欧美/日韩/新马/其他/空，
     * 而麦动 UI 传的是「中国」「外国」，故在此做国别聚合映射。
     */
    private fun regionSet(area: String?): Set<String>? = when (area.orEmpty()) {
        "", "全部" -> null
        "内地", "大陆" -> setOf("大陆")
        "港台" -> setOf("港台")
        "中国" -> setOf("大陆", "港台")
        "外国", "海外" -> setOf("欧美", "日韩", "新马")
        "日韩" -> setOf("日韩")
        "欧美" -> setOf("欧美")
        "新马" -> setOf("新马")
        else -> setOf(area.orEmpty())
    }

    /** UI 传入的性别 → YC singers.gender 数值；-1 表示不限 */
    private fun genderKey(type: String?): Int = when {
        type.isNullOrBlank() || type == "全部" -> -1
        "男" in type -> 1
        "女" in type -> 2
        "组合" in type -> 3
        else -> -1
    }

    /** gender 数值 → 展示文案（1=男 2=女 3=组合；0=未知 4=其他 → 归「其他」） */
    private fun genderLabel(gender: Int): String = when (gender) {
        1 -> "男"
        2 -> "女"
        3 -> "组合"
        else -> "其他"
    }

    override fun songsBySinger(singerId: String, offset: Int, limit: Int): MutableList<Song> =
        searchSongsBySinger(singerId, "", offset, limit)

    override fun countSongsBySinger(singerId: String): Int = countSearchSongsBySinger(singerId, "")

    override fun searchSongsBySinger(singerId: String, keyword: String?, offset: Int, limit: Int): MutableList<Song> {
        val i = requireIdx() ?: return mutableListOf()
        val rawId = YcCatalogIds.rawId(singerId)
        val sid = rawId.toIntOrNull() ?: 0
        val hits = YcSongIndex.queryIds(i, YcSongIndex.QuerySpec(
            keyword = keyword.orEmpty(),
            singerId = sid,
        ))
        return slice(i, hits, offset, limit)
    }

    override fun countSearchSongsBySinger(singerId: String, keyword: String?): Int {
        val i = requireIdx() ?: return 0
        val rawId = YcCatalogIds.rawId(singerId)
        val sid = rawId.toIntOrNull() ?: 0
        return YcSongIndex.queryIds(i, YcSongIndex.QuerySpec(
            keyword = keyword.orEmpty(),
            singerId = sid,
        )).size
    }

    override fun songsBySingerName(singerName: String, offset: Int, limit: Int): MutableList<Song> {
        val i = requireIdx() ?: return mutableListOf()
        val hits = YcSongIndex.queryIds(i, YcSongIndex.QuerySpec(singerName = singerName))
        return slice(i, hits, offset, limit)
    }

    override fun countSongsBySingerName(singerName: String): Int {
        val i = requireIdx() ?: return 0
        return YcSongIndex.queryIds(i, YcSongIndex.QuerySpec(singerName = singerName)).size
    }

    // ---------------- 歌单 / 榜单 ----------------

    override fun playlists(offset: Int, limit: Int): MutableList<Array<String?>> = categoryPlaylists("", offset, limit)

    override fun categoryPlaylists(keyword: String?, offset: Int, limit: Int): MutableList<Array<String?>> {
        val i = requireIdx() ?: return mutableListOf()
        val kw = keyword.orEmpty().trim().lowercase()
        val out = ArrayList<Array<String?>>()
        var skipped = 0
        for ((idx, name) in i.categories.withIndex()) {
            if (kw.isNotEmpty() && !name.lowercase().contains(kw)) continue
            if (skipped < offset) { skipped++; continue }
            val count = i.catePost[name.trim().lowercase()]?.size ?: 0
            out.add(arrayOf(
                YcCatalogIds.playlistId(YcCatalogIds.categoryPayload(idx), 3),
                name,
                count.toString(),
                "0",
            ))
            if (out.size >= limit) break
        }
        return out
    }

    override fun categoryPlaylistCount(keyword: String?): Int {
        val i = requireIdx() ?: return 0
        val kw = keyword.orEmpty().trim().lowercase()
        if (kw.isEmpty()) return i.categories.size
        var n = 0
        for (name in i.categories) if (name.lowercase().contains(kw)) n++
        return n
    }

    /** YC 曲库只有「点播热歌榜」一个榜单，语义合成到分类歌单之外 */
    override fun rankPlaylists(): MutableList<Array<String?>> {
        val i = requireIdx() ?: return mutableListOf()
        val count = minOf(50, i.songCount)
        return mutableListOf(arrayOf(YcCatalogIds.playlistId(YcCatalogIds.PLAYLIST_HOT, 4), "点播热歌榜", count.toString(), "0"))
    }

    override fun rankSongs(playlistId: String, offset: Int, limit: Int): MutableList<Song> =
        songsInPlaylist(playlistId, offset, limit)

    override fun rankSongCount(playlistId: String): Int = playlistSongCount(playlistId)

    override fun playlistSongCount(playlistId: String): Int {
        val i = requireIdx() ?: return 0
        val payload = YcCatalogIds.parsePlaylist(playlistId)?.second ?: return 0
        if (payload == YcCatalogIds.PLAYLIST_HOT) return minOf(50, i.songCount)
        val idx = payload.removePrefix(YcCatalogIds.PLAYLIST_CATEGORY_PREFIX).toIntOrNull() ?: return 0
        val name = i.categories.getOrNull(idx) ?: return 0
        return i.catePost[name.trim().lowercase()]?.size ?: 0
    }

    override fun songsInPlaylist(playlistId: String, offset: Int, limit: Int): MutableList<Song> {
        val i = requireIdx() ?: return mutableListOf()
        val payload = YcCatalogIds.parsePlaylist(playlistId)?.second ?: return mutableListOf()
        if (payload == YcCatalogIds.PLAYLIST_HOT) {
            return slice(i, topRange(minOf(50, i.songCount), offset, limit), 0, limit)
        }
        val idx = payload.removePrefix(YcCatalogIds.PLAYLIST_CATEGORY_PREFIX).toIntOrNull() ?: return mutableListOf()
        val name = i.categories.getOrNull(idx) ?: return mutableListOf()
        val hits = YcSongIndex.queryIds(i, YcSongIndex.QuerySpec(category = name))
        return slice(i, hits, offset, limit)
    }

    override fun searchSongsInPlaylist(playlistId: String, keyword: String?, offset: Int, limit: Int): MutableList<Song> {
        val i = requireIdx() ?: return mutableListOf()
        val payload = YcCatalogIds.parsePlaylist(playlistId)?.second ?: return mutableListOf()
        val category = if (payload == YcCatalogIds.PLAYLIST_HOT) "" else {
            val idx = payload.removePrefix(YcCatalogIds.PLAYLIST_CATEGORY_PREFIX).toIntOrNull() ?: return mutableListOf()
            i.categories.getOrNull(idx) ?: return mutableListOf()
        }
        val hits = YcSongIndex.queryIds(i, YcSongIndex.QuerySpec(
            keyword = keyword.orEmpty(),
            category = category,
        ))
        return slice(i, hits, offset, limit)
    }

    override fun countSearchSongsInPlaylist(playlistId: String, keyword: String?): Int {
        val i = requireIdx() ?: return 0
        val payload = YcCatalogIds.parsePlaylist(playlistId)?.second ?: return 0
        val category = if (payload == YcCatalogIds.PLAYLIST_HOT) "" else {
            val idx = payload.removePrefix(YcCatalogIds.PLAYLIST_CATEGORY_PREFIX).toIntOrNull() ?: return 0
            i.categories.getOrNull(idx) ?: return 0
        }
        return YcSongIndex.queryIds(i, YcSongIndex.QuerySpec(
            keyword = keyword.orEmpty(),
            category = category,
        )).size
    }

    // ---------------- 单曲 / 本地文件 ----------------

    override fun songById(songId: String?): Song? {
        val i = requireIdx() ?: return null
        if (songId.isNullOrBlank()) return null
        val raw = YcCatalogIds.rawId(songId)
        val id = raw.toLongOrNull() ?: return null
        val k = i.idxOfId(id)
        return if (k >= 0) i.song(k) else null
    }

    override fun matchLegacySong(legacy: Song): Song? {
        val i = requireIdx() ?: return null
        val title = legacy.title.orEmpty().trim()
            .replace(Regex("(?i)\\s*[(（]HD[)）]\\s*$"), "")
        if (title.isEmpty()) return null
        fun key(v: String?): String = java.text.Normalizer.normalize(v.orEmpty(),
            java.text.Normalizer.Form.NFKC).replace(Regex("[\\s/、&]+"), "").lowercase(java.util.Locale.ROOT)
        val target = key(legacy.singer)
        val hits = YcSongIndex.queryIds(i, YcSongIndex.QuerySpec(keyword = title))
        val cands = ArrayList<Song>()
        for (k in hits) {
            val s = i.song(k)
            if (key(s.singer) == target) cands.add(s)
            if (cands.size > 1) break
        }
        return cands.singleOrNull()
    }

    override fun songsByFilenames(filenames: Collection<String>): MutableList<Song> = mutableListOf()

    // YC 为纯在线曲库，编号空间与本地文件的 i歌霸编号不同，禁止按编号误挂本地文件
    override fun songsByNumbers(numbers: Collection<String>): MutableList<Song> = mutableListOf()

    override fun localPathSongs(): MutableList<Song> = mutableListOf()

    /** 命中下标切片物化（避免一次性构造大量 Song 对象） */
    private fun slice(i: YcSongIndex.Idx, hits: IntArray, offset: Int, limit: Int): MutableList<Song> {
        val out = ArrayList<Song>(minOf(limit.coerceAtLeast(0), hits.size))
        var skipped = 0
        for (k in hits) {
            if (skipped < offset) { skipped++; continue }
            out.add(i.song(k))
            if (out.size >= limit) break
        }
        return out
    }

    /** 前 total 项中取 [offset, offset+limit) 区间，返回下标数组 */
    private fun topRange(total: Int, offset: Int, limit: Int): IntArray {
        if (offset >= total || limit <= 0) return IntArray(0)
        val end = minOf(total, offset + limit)
        return IntArray(end - offset) { offset + it }
    }

    companion object {
        private const val TAG = "YcCatalog"

        /** 后台执行曲库加载（下载索引 + 载入内存） */
        fun loadAsync(context: Context, onDone: (Boolean) -> Unit): java.util.concurrent.Future<*> {
            val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "yc-catalog-load").apply { isDaemon = true } }
            return pool.submit {
                val ok = try {
                    YcIndexCatalog(context.applicationContext).open()
                } catch (e: Exception) {
                    Log.w(TAG, "曲库加载失败: ${e.message}")
                    false
                }
                onDone(ok)
                pool.shutdown()
                ok
            }
        }
    }
}

/** YC 曲库的 ID 命名空间（与 i歌霸的 igeba: 前缀隔离，避免收藏/已点列表串台） */
object YcCatalogIds {
    const val PREFIX = "yc"
    private const val PLAYLIST_PREFIX = "$PREFIX:playlist:"

    /** 热歌榜 payload（歌单 ID 尾段） */
    const val PLAYLIST_HOT = "hot"

    /** 分类歌单 payload 前缀 */
    const val PLAYLIST_CATEGORY_PREFIX = "cat"

    /** 取 ID 的数字部分（song/singer 用） */
    fun rawId(id: String): String = id.substringAfterLast(':')

    fun songId(id: Long): String = "$PREFIX:song:$id"
    fun singerId(id: Int): String = "$PREFIX:singer:$id"

    /** 歌单 ID：yc:playlist:<type>:<payload>（payload 不含冒号，保证可解析） */
    fun playlistId(payload: String, type: Int): String = "$PLAYLIST_PREFIX$type:$payload"

    /** 分类歌单 payload：cat<分类序号> */
    fun categoryPayload(index: Int): String = "$PLAYLIST_CATEGORY_PREFIX$index"

    /** 解析歌单 ID → (type, payload)；非 YC 歌单 ID 返回 null */
    fun parsePlaylist(id: String): Pair<Int, String>? {
        if (!id.startsWith(PLAYLIST_PREFIX)) return null
        val rest = id.substring(PLAYLIST_PREFIX.length)
        val sep = rest.indexOf(':')
        if (sep <= 0) return null
        val type = rest.substring(0, sep).toIntOrNull() ?: return null
        return type to rest.substring(sep + 1)
    }
}
