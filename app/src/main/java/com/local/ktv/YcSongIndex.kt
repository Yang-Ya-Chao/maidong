package com.local.ktv

import android.util.Log
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream

/*
 * 麦动 KTV（https://gitee.com/yangyachao-X/maidong-ktv）衍生贡献
 * YC 曲库 / YC 在线解密播放模块 —— 由 by耗子 提供
 * 原作者：麦动开发者（抖音@杨家三郎）
 * 本衍生版本遵循仓库根目录《麦动 App 软件许可及非商用协议》。
 */

/**
 * YC 曲库全量内存索引（点歌机同款：运行时零 SQL，全部内存查表）。
 *
 * 索引缓存由服务端 indexgen 生成（song_index_{version}.cache），客户端只做读取：
 *   - 并行数组按点播热度降序存放（下标即热度排名，song(i).num = 排名 1..N）
 *   - titlePost / pyPost: 歌名逐字 / 首拼逐字符倒排（posting 按热度序）
 *   - catePost / bySingerName / bySingerId / idKeys: 分类·歌手·收藏的 O(1) 定位
 *   - Song 对象不常驻，查询命中时按需物化
 *
 * 常驻约 50MB（34 万首），须配合 largeHeap。
 */
object YcSongIndex {

    /** singers 表行（与 indexgen SingerRow / 服务端 loadSingers SQL 口径一致） */
    class SingerRow(
        val id: Int,
        val name: String,
        /** 已 lowercase() */
        val py: String,
        val region: String,
        val gender: Int,
        /** 图床直链；空串表示无图 */
        val photoUrl: String = "",
    )

    class Idx internal constructor(
        internal val n: Int,
        internal val ids: LongArray,
        internal val titles: Array<String>,
        internal val singers: Array<String>,
        internal val pys: Array<String>,
        internal val cates: Array<String>,
        internal val langs: Array<String>,
        internal val durs: IntArray,
        internal val newFlags: BooleanArray,
        internal val playCounts: IntArray,
        internal val sids: IntArray,
        internal val slots: Array<Array<String?>?>,
        internal val titlePost: Map<Char, IntArray>,
        internal val pyPost: Map<Char, IntArray>,
        internal val catePost: Map<String, IntArray>,
        internal val bySingerName: Map<String, IntArray>,
        internal val bySingerId: Map<Int, IntArray>,
        internal val idKeys: LongArray,
        internal val idVals: IntArray,
        val categories: List<String>,
        val singerRows: List<SingerRow>,
    ) {
        val songCount: Int get() = n

        /** 各语种歌曲数（懒计算一次，供语种标签栏使用） */
        val langCounts: Map<String, Int> by lazy {
            val m = HashMap<String, Int>()
            for (i in 0 until n) {
                val l = langs[i]
                if (l.isNotEmpty()) m[l] = (m[l] ?: 0) + 1
            }
            m
        }

        fun idxOfId(id: Long): Int {
            var lo = 0
            var hi = idKeys.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                when {
                    idKeys[mid] < id -> lo = mid + 1
                    idKeys[mid] > id -> hi = mid - 1
                    else -> return idVals[mid]
                }
            }
            return -1
        }

        /** 按需物化第 i 首歌（下标即热度排名） */
        fun song(i: Int): Song = Song().apply {
            id = YcCatalogIds.songId(ids[i])
            dbId = id
            sourceSongNumber = ids[i].toString()
            title = titles[i]
            singer = singers[i]
            singerNames = singer
            sourceDurationSeconds = durs[i]
            category = cates[i].ifEmpty { "未分类" }
            pinyin = pys[i]
            language = langs[i]
            playCount = playCounts[i]
            remote = true
        }
    }

    @Volatile private var idx: Idx? = null
    private val lock = Any()

    fun ifReady(): Idx? = idx

    private const val MAGIC = 0x53474E44   // "SGND"
    private const val FORMAT = 4

    /** 索引缓存文件名（与服务端 song_index_{version}.cache 口径一致） */
    fun cacheFile(context: android.content.Context, version: String): File {
        val safe = version.filter { it.isLetterOrDigit() || it == '.' || it == '_' }.ifEmpty { "v0" }
        return File(context.filesDir, "song_index_$safe.cache")
    }

    /** 头部校验：MAGIC/FORMAT/歌数合法即视为完整下载 */
    fun validateCacheFile(f: File): Boolean {
        if (!f.isFile || f.length() < 16) return false
        try {
            DataInputStream(BufferedInputStream(FileInputStream(f), 1 shl 20)).use { inp ->
                if (inp.readInt() != MAGIC) return false
                if (inp.readInt() != FORMAT) return false
                val n = inp.readInt()
                return n in 1..5_000_000
            }
        } catch (e: Throwable) {
            return false
        }
    }

    /**
     * 载入索引缓存（秒级）。返回 null 表示缓存缺失/损坏。
     * 损坏时删除缓存，下次重新下载。
     */
    fun load(context: android.content.Context, version: String): Idx? {
        idx?.let { return it }
        synchronized(lock) {
            idx?.let { return it }
            val f = cacheFile(context, version)
            if (!f.isFile) return null
            return try {
                val t0 = System.currentTimeMillis()
                val loaded = loadFromCache(f)
                idx = loaded
                Log.i(TAG, "索引缓存载入：${loaded.songCount}首，耗时 ${System.currentTimeMillis() - t0}ms")
                loaded
            } catch (e: Throwable) {
                Log.w(TAG, "索引缓存损坏，删除重建: ${e.message}")
                f.delete()
                null
            }
        }
    }

    /** 曲库被新版本覆盖后调用：清内存索引 + 删缓存文件 */
    fun invalidate(context: android.content.Context) {
        synchronized(lock) { idx = null }
        context.filesDir.listFiles()?.filter { it.name.startsWith("song_index_") }?.forEach { it.delete() }
    }

    /**
     * 布局：MAGIC→FORMAT→n→ids→durs→playCounts→sids→newFlags(字节)→titles→pys→singers→
     *  cates→langs→slots(mask+非空槽)→titlePost→pyPost→catePost→bySingerName→bySingerId→
     *  idKeys→idVals→categories→singers表段。
     *  乱序/截断必抛异常 → 调用方捕获后删缓存重下。
     */
    private fun loadFromCache(f: File): Idx {
        DataInputStream(BufferedInputStream(FileInputStream(f), 1 shl 20)).use { inp ->
            if (inp.readInt() != MAGIC) throw IllegalStateException("magic 不符")
            if (inp.readInt() != FORMAT) throw IllegalStateException("format 版本不符")
            val n = inp.readInt()
            if (n <= 0 || n > 5_000_000) throw IllegalStateException("歌数异常: $n")
            val ids = LongArray(n); for (i in 0 until n) ids[i] = inp.readLong()
            val durs = IntArray(n); for (i in 0 until n) durs[i] = inp.readInt()
            val playCounts = IntArray(n); for (i in 0 until n) playCounts[i] = inp.readInt()
            val sids = IntArray(n); for (i in 0 until n) sids[i] = inp.readInt()
            val flagBytes = ByteArray(n)
            inp.readFully(flagBytes)
            val newFlags = BooleanArray(n) { flagBytes[it].toInt() != 0 }
            val titles = Array(n) { inp.rstr() }
            val pys = Array(n) { inp.rstr() }
            val singers = Array(n) { inp.rstr() }
            // 分类归一：源库 category 列混入 711 个纯数字（歌曲编号被误填进分类列）+ 若干歌名/后缀脏值，
            // 不归一会让分类页出现 60+ 页垃圾卡片；载入时收敛到 19 个真实分类
            val cates = Array(n) { normalizeCategory(inp.rstr()) }
            // 语种归一：源库 language 列混有歌名（"听海(mtv)国语"等），载入时收敛到已知语种
            val langs = Array(n) { normalizeLanguage(inp.rstr()) }
            val slots = arrayOfNulls<Array<String?>?>(n)
            for (i in 0 until n) {
                val mask = inp.readUnsignedByte()
                if (mask != 0) {
                    val s = arrayOfNulls<String>(6)
                    for (k in 0..5) if (mask and (1 shl (k + 1)) != 0) s[k] = inp.rstr()
                    slots[i] = s
                }
            }
            val titlePost = readCharPost(inp)
            val pyPost = readCharPost(inp)
            readStrPost(inp)   // 原始分类倒排（键为未归一的脏值，弃用；下面按归一后的 cates 重建）
            val bySingerName = readStrPost(inp)
            val byIdSize = inp.readInt()
            val bySingerId = HashMap<Int, IntArray>(byIdSize * 2)
            for (t in 0 until byIdSize) {
                val k = inp.readInt()
                val len = inp.readInt()
                val arr = IntArray(len)
                for (j in 0 until len) arr[j] = inp.readInt()
                bySingerId[k] = arr
            }
            val idKeys = LongArray(n); for (i in 0 until n) idKeys[i] = inp.readLong()
            val idVals = IntArray(n); for (i in 0 until n) idVals[i] = inp.readInt()
            val catCnt = inp.readInt()
            repeat(catCnt) { inp.rstr() }   // 原始分类清单（脏值多，弃用；下面按归一后的 cates 重建）
            val sgCnt = inp.readInt()
            val singerRows = ArrayList<SingerRow>(sgCnt)
            repeat(sgCnt) {
                val id = inp.readInt()
                val name = inp.rstr()
                val py = inp.rstr()
                val region = inp.rstr()
                val gender = inp.readInt()
                val photoUrl = inp.rstr()
                singerRows.add(SingerRow(id, name, py, region, gender, photoUrl))
            }
            // 按归一后的 cates 重建分类倒排与分类清单（热度序）
            // 1) 统计各分类歌曲数；2) 低于阈值的分类并入「其他」；3) 重建倒排与展示清单
            val cateCntMap = HashMap<String, Int>(64)
            for (i in 0 until n) {
                val v = cates[i]
                if (v.isNotEmpty()) cateCntMap[v] = (cateCntMap[v] ?: 0) + 1
            }
            for (i in 0 until n) {
                val v = cates[i]
                if (v.isEmpty() || v == "其他") continue
                if ((cateCntMap[v] ?: 0) < CATE_MIN_SONGS && v !in CATE_ORDER) cates[i] = "其他"
            }
            val cateBuf = HashMap<String, ArrayList<Int>>(64)
            for (i in 0 until n) {
                val v = cates[i]
                if (v.isNotEmpty()) cateBuf.getOrPut(v.lowercase()) { ArrayList() }.add(i)
            }
            val catePost = HashMap<String, IntArray>(cateBuf.size * 2)
            for ((k, v) in cateBuf) catePost[k] = v.toIntArray()
            val categories = ArrayList<String>(cateBuf.size)
            for (name in CATE_ORDER) {
                val arr = catePost[name.lowercase()]
                if (arr != null && arr.size >= CATE_MIN_SONGS) categories.add(name)
            }
            // 白名单外但歌曲数达标的分类也保留（防止新增分类被漏掉）
            for ((k, v) in catePost) {
                if (v.size < CATE_MIN_SONGS) continue
                if (categories.any { it.lowercase() == k }) continue
                categories.add(k)
            }
            return Idx(
                n, ids, titles, singers, pys, cates, langs, durs, newFlags, playCounts,
                sids, slots, titlePost, pyPost, catePost, bySingerName, bySingerId,
                idKeys, idVals, categories, singerRows,
            )
        }
    }

    /** Int 字节长前缀 + UTF-8（不用 writeUTF：其 2 字节长前缀上限 64KB） */
    private fun DataInputStream.rstr(): String {
        val len = readInt()
        val b = ByteArray(len)
        readFully(b)
        return String(b, Charsets.UTF_8)
    }

    private fun readCharPost(inp: DataInputStream): HashMap<Char, IntArray> {
        val size = inp.readInt()
        val out = HashMap<Char, IntArray>(size * 2)
        for (t in 0 until size) {
            val ch = inp.readInt().toChar()
            val len = inp.readInt()
            val arr = IntArray(len)
            for (j in 0 until len) arr[j] = inp.readInt()
            out[ch] = arr
        }
        return out
    }

    private fun readStrPost(inp: DataInputStream): HashMap<String, IntArray> {
        val size = inp.readInt()
        val out = HashMap<String, IntArray>(size * 2)
        for (t in 0 until size) {
            val k = inp.rstr()
            val len = inp.readInt()
            val arr = IntArray(len)
            for (j in 0 until len) arr[j] = inp.readInt()
            out[k] = arr
        }
        return out
    }

    // ================= 查询（全部毫秒级） =================

    /** 有序 IntArray 归并去重并集 */
    private fun union(a: IntArray, b: IntArray): IntArray {
        if (a.isEmpty()) return b
        if (b.isEmpty()) return a
        val out = IntArray(a.size + b.size)
        var i = 0; var j = 0; var w = 0
        while (i < a.size && j < b.size) {
            val v = when {
                a[i] < b[j] -> a[i++]
                a[i] > b[j] -> b[j++]
                else -> { j++; a[i++] }
            }
            out[w++] = v
        }
        while (i < a.size) out[w++] = a[i++]
        while (j < b.size) out[w++] = b[j++]
        return if (w == out.size) out else out.copyOf(w)
    }

    /** 有序数组去重（共享 posting 不可原地改，无重复时零拷贝返回） */
    private fun dedupeSorted(a: IntArray): IntArray {
        for (r in 1 until a.size) if (a[r] == a[r - 1]) {
            val out = IntArray(a.size)
            var w = 0
            for (x in a) { if (w == 0 || out[w - 1] != x) out[w++] = x }
            return out.copyOf(w)
        }
        return a
    }

    /** 取各字符 posting 中最短者起步；任一字符无 posting → 该侧不可能命中 */
    private fun smallest(map: Map<Char, IntArray>, keys: List<Char>): IntArray? {
        var best: IntArray? = null
        for (k in keys) {
            val p = map[k] ?: return null
            if (best == null || p.size < best.size) best = p
        }
        return best
    }

    private fun charsOf(s: String): List<Char> {
        val out = ArrayList<Char>(s.length)
        for (ch in s) if (ch !in out) out.add(ch)
        return out
    }

    private val LANG_KNOWN = setOf("国语", "粤语", "英语", "日语", "韩语", "闽南语", "台语", "方言")

    /**
     * 语种归一表：源库 language 列混入了大量歌名（"听海(mtv)国语"/"星语心愿(mtv)国语"/
     * "不负相思(抖音神曲)"）和英文歌名，直接当语种用会让「语种」标签栏出现几十个垃圾项。
     * 规则：整体匹配 → 尾部/首部语种前后缀 → 括号内外 → 仍不认识的一律归「其他」。
     */
    private val LANG_ALIAS = mapOf(
        "粤语" to "粤语", "国语" to "国语", "英语" to "英语", "英文" to "英语",
        "日语" to "日语", "韩语" to "韩语", "台语" to "台语", "闽南语" to "闽南语",
        "闽南" to "闽南语", "潮语" to "潮语", "闽语" to "闽语", "方言" to "方言",
        "越南语" to "越南语", "泰语" to "泰语", "马来语" to "马来语", "苗语" to "苗语",
        "藏语" to "藏语", "西语" to "西语", "俄语" to "俄语", "彝语" to "彝语",
        "客家语" to "客家语", "婺剧" to "婺剧", "潮汕语" to "潮语", "梵语" to "梵语",
        "印尼" to "印尼", "其它" to "其他", "其他" to "其他",
    )

    /** 仅整体匹配、不参与前后缀扫描的取值（单字/繁体变体，避免把歌名误判成语种） */
    private val LANG_FULL_ONLY = mapOf(
        "国" to "国语", "粵語" to "粤语", "國語" to "国语", "英語" to "英语",
        "台語" to "台语", "臺語" to "台语", "閩南語" to "闽南语", "日語" to "日语",
        "韓語" to "韩语", "越南語" to "越南语", "泰語" to "泰语", "馬來語" to "马来语",
        "俄語" to "俄语", "藏語" to "藏语", "潮語" to "潮语", "閩語" to "闽语",
    )

    /** 语种归一：把歌名/脏值收敛到已知语种，未知一律归「其他」 */
    fun normalizeLanguage(raw: String): String {
        val v = raw.trim().trimEnd(')', '）', '.', '。', ' ', '　')
        if (v.isEmpty()) return ""
        LANG_ALIAS[v]?.let { return it }
        LANG_FULL_ONLY[v]?.let { return it }
        // 尾部语种后缀："真的爱你(演唱会)粤语" → 粤语；"听海(mtv)国语" → 国语；"台语语" → 台语
        for ((k, mapped) in LANG_ALIAS) {
            if (v.length > k.length && v.endsWith(k)) return mapped
        }
        // 首部语种前缀："国语双轨" → 国语
        for ((k, mapped) in LANG_ALIAS) {
            if (v.length > k.length && v.startsWith(k)) return mapped
        }
        // 括号内外含语种："在公园里(国语" → 国语；"国语(1)" → 国语
        val open = v.indexOf('(')
        val open2 = v.indexOf('（')
        val idx = when {
            open < 0 -> open2
            open2 < 0 -> open
            else -> minOf(open, open2)
        }
        if (idx >= 0) {
            LANG_ALIAS[v.substring(0, idx).trim()]?.let { return it }
            LANG_ALIAS[v.substring(idx + 1).trim().trimEnd(')', '）')]?.let { return it }
        }
        return "其他"
    }

    /** 语种过滤（归一后精确匹配即可） */
    private fun langOk(lang: String, v: String): Boolean = when {
        lang.isEmpty() || lang == "全部" -> true
        lang == "__OTHER__" -> v.isNotEmpty() && v !in LANG_KNOWN
        else -> v == lang
    }

    /** 分类标签栏展示顺序（库中实际存在才显示） */
    private val CATE_ORDER = listOf(
        "流行", "DJ", "合唱", "戏曲", "民歌", "儿歌", "情歌", "祝福", "对唱",
        "影视", "怀旧", "革命", "MV", "民族", "舞曲", "军旅", "迪斯科",
        "生日歌", "喜庆", "民俗", "经典", "电影插曲", "其他",
    )

    /** 分类最小歌曲数：低于此值的长尾脏值并入「其他」 */
    private const val CATE_MIN_SONGS = 3

    /** 分类别名：同一分类的多种写法收敛到一个名字 */
    private val CATE_ALIAS = mapOf(
        "合唱歌曲" to "合唱", "合唱(1)" to "合唱", "合唱 (1)" to "合唱",
        "革命歌" to "革命", "怀旧歌" to "怀旧", "怀旧经典" to "怀旧",
        "hd高清" to "MV", "动画片)" to "动画片",
        "生日歌_喜庆歌" to "生日歌",
    )

    /** 分类脏值标记：命中即归「其他」（歌名/片源后缀/网址被误填进分类列） */
    private val CATE_JUNK = listOf("(mtv)", "(演唱会)", "(现场版)", "www.", "_全部hi", "dvd_", "双语种")

    /**
     * 分类归一：源库 category 列有 765 个不同值，其中 711 个是纯数字（歌曲编号被误填进分类列，
     * 各 1 首）+ 若干歌名（"只要平凡"/"满工(mtv)"）和片源后缀。不归一会让分类页出现 60+ 页垃圾卡片。
     */
    fun normalizeCategory(raw: String): String {
        val v = raw.trim()
        if (v.isEmpty()) return ""
        CATE_ALIAS[v]?.let { return it }
        // 纯数字 / "数字(数字)"：歌曲编号被误填进分类列
        val head = v.substringBefore('(').substringBefore('（').trim()
        if (head.isNotEmpty() && head.all { it.isDigit() }) return "其他"
        val low = v.lowercase()
        for (m in CATE_JUNK) if (low.contains(m)) return "其他"
        if (v.length > 5) return "其他"
        return v
    }

    /**
     * 全库搜索：倒排字符交集出候选（超集）→ 连续子串验证 →
     * 字母输入按「首拼精确 > 前缀 > 包含」两轮分级、组内热度序；中文输入纯热度序。
     */
    fun search(idx: Idx, raw: String, limit: Int, lang: String): List<Song> {
        val out = ArrayList<Song>(limit)
        val q = raw.lowercase()
        if (q.isEmpty()) {
            for (i in 0 until idx.n) {
                if (langOk(lang, idx.langs[i])) { out.add(idx.song(i)); if (out.size >= limit) break }
            }
            return out
        }
        val tCand = smallest(idx.titlePost, charsOf(q))
        val pCand = smallest(idx.pyPost, charsOf(q))
        var cand: IntArray = when {
            tCand == null -> IntArray(0)
            pCand == null -> tCand
            else -> union(tCand, pCand)
        }
        cand = dedupeSorted(cand)
        if (cand.isEmpty()) return out

        if (q.all { it in 'a'..'z' }) {
            val seen = HashSet<Int>()
            for (i in cand) {
                val t = idx.titles[i]; val py = idx.pys[i]
                if (!langOk(lang, idx.langs[i])) continue
                if (py == q || py.startsWith(q) || t.startsWith(q, ignoreCase = true)) {
                    out.add(idx.song(i)); seen.add(i)
                    if (out.size >= limit) return out
                }
            }
            for (i in cand) {
                if (i in seen) continue
                if (!langOk(lang, idx.langs[i])) continue
                if (idx.pys[i].contains(q) || idx.titles[i].contains(q, ignoreCase = true)) {
                    out.add(idx.song(i)); if (out.size >= limit) break
                }
            }
            return out
        }
        for (i in cand) {
            if (!langOk(lang, idx.langs[i])) continue
            if (idx.titles[i].contains(q, ignoreCase = true) || idx.pys[i].contains(q)) {
                out.add(idx.song(i)); if (out.size >= limit) break
            }
        }
        return out
    }

    /** 分类歌曲：等值 posting 毫秒级；弱命中兜底全表包含扫描 */
    fun byCategory(idx: Idx, cate: String, limit: Int): List<Song> {
        val key = cate.trim().lowercase()
        val arr = idx.catePost[key]
        if (arr != null && arr.size >= minOf(limit, 10)) {
            val out = ArrayList<Song>(minOf(arr.size, limit))
            for (i in arr) { out.add(idx.song(i)); if (out.size >= limit) break }
            return out
        }
        val out = ArrayList<Song>(limit)
        for (i in 0 until idx.n) {
            if (idx.cates[i].contains(cate, ignoreCase = true)) {
                out.add(idx.song(i)); if (out.size >= limit) break
            }
        }
        return out
    }

    /** 歌手反查：singer_id / 主名 / singer1-6 槽位等值，热度序 */
    fun bySinger(idx: Idx, singerId: Int, name: String, limit: Int = 500): List<Song> {
        val nKey = name.trim().lowercase()
        val byId = if (singerId > 0) idx.bySingerId[singerId] ?: IntArray(0) else IntArray(0)
        val byName = if (nKey.isEmpty()) IntArray(0) else idx.bySingerName[nKey] ?: IntArray(0)
        val merged = union(byId, byName)
        val out = ArrayList<Song>(minOf(merged.size, limit))
        for (i in merged) { out.add(idx.song(i)); if (out.size >= limit) break }
        return out
    }

    /** 热度榜 top-N */
    fun top(idx: Idx, limit: Int): List<Song> {
        val out = ArrayList<Song>(minOf(limit, idx.n))
        for (i in 0 until minOf(limit, idx.n)) out.add(idx.song(i))
        return out
    }

    /** id 集合 → 热度序 Song 列表 */
    fun byIds(idx: Idx, ids: Collection<String>): List<Song> {
        val hits = ArrayList<Int>(ids.size)
        for (s in ids) {
            val id = s.toLongOrNull() ?: continue
            val i = idx.idxOfId(id)
            if (i >= 0) hits.add(i)
        }
        hits.sort()
        val out = ArrayList<Song>(hits.size)
        for (i in hits) out.add(idx.song(i))
        return out
    }

    /** 新歌：is_new 标记为真的歌，按热度序取前 N */
    fun byNew(idx: Idx, limit: Int): List<Song> {
        val out = ArrayList<Song>(minOf(limit, idx.n))
        for (i in 0 until idx.n) {
            if (!idx.newFlags[i]) continue
            out.add(idx.song(i))
            if (out.size >= limit) break
        }
        return out
    }

    /**
     * 语种标签栏：固定顺序 + 库中实际存在（且有足够歌曲）的语种。
     * 归一后只会出现已知语种与「其他」，不会把歌名当标签。
     */
    fun languages(idx: Idx): List<String> {
        val counts = idx.langCounts
        val order = listOf(
            "国语", "粤语", "英语", "日语", "韩语", "闽南语", "台语", "方言",
            "潮语", "闽语", "越南语", "泰语", "马来语", "苗语", "藏语", "西语",
            "俄语", "彝语", "客家语", "婺剧", "梵语", "印尼", "其他",
        )
        val out = ArrayList<String>()
        for (l in order) if ((counts[l] ?: 0) > 0) out.add(l)
        return out
    }

    /** 按语种取歌（「__OTHER__」= 不在已知语种集合内） */
    fun byLanguage(idx: Idx, lang: String, limit: Int): List<Song> {
        if (lang.isEmpty()) return top(idx, limit)
        val out = ArrayList<Song>(minOf(limit, idx.n))
        for (i in 0 until idx.n) {
            if (!langOk(lang, idx.langs[i])) continue
            out.add(idx.song(i))
            if (out.size >= limit) break
        }
        return out
    }

    // ================= 多维求交查询 =================

    /** 查询规格：分类 / 歌手 / 语种 / 新歌 / 关键词 全部为 AND 关系 */
    class QuerySpec(
        val keyword: String = "",
        val searchMode: String = "song",
        val language: String = "",
        val category: String = "",
        val singerName: String = "",
        val singerId: Int = 0,
        val isNew: Boolean = false,
    ) {
        val categoryOn: Boolean get() = category.isNotBlank() && category != "全部"
        val isAllPass: Boolean
            get() = keyword.isBlank() && !categoryOn && language.isBlank() &&
                singerName.isBlank() && singerId <= 0 && !isNew
    }

    /** 升序数组求交 */
    private fun intersect(a: IntArray, b: IntArray): IntArray {
        if (a.isEmpty() || b.isEmpty()) return IntArray(0)
        val out = IntArray(minOf(a.size, b.size))
        var i = 0; var j = 0; var w = 0
        while (i < a.size && j < b.size) {
            when {
                a[i] < b[j] -> i++
                a[i] > b[j] -> j++
                else -> { out[w++] = a[i]; i++; j++ }
            }
        }
        return if (w == out.size) out else out.copyOf(w)
    }

    /**
     * 显示歌手名（singer_name 列）→ 下标倒排，按需构建并缓存。
     * 与 bySingerName 的区别：不含 singer1-6 槽位成员。
     */
    @Volatile private var displayNameTag: Int = 0
    @Volatile private var displayNamePost: HashMap<String, IntArray>? = null

    private fun displayNamePostings(idx: Idx): HashMap<String, IntArray> {
        val tag = System.identityHashCode(idx)
        val cached = displayNamePost
        if (cached != null && displayNameTag == tag) return cached
        val counts = HashMap<String, Int>(1 shl 17)
        for (i in 0 until idx.n) {
            val s = idx.singers[i]
            if (s.isEmpty()) continue
            val k = s.lowercase()
            counts[k] = (counts[k] ?: 0) + 1
        }
        val out = HashMap<String, IntArray>(counts.size * 2)
        for ((k, c) in counts) out[k] = IntArray(c)
        val pos = HashMap<String, Int>(counts.size * 2)
        for (i in 0 until idx.n) {
            val s = idx.singers[i]
            if (s.isEmpty()) continue
            val k = s.lowercase()
            val arr = out[k]!!
            arr[pos.getOrPut(k) { 0 }] = i
            pos[k] = pos[k]!! + 1
        }
        displayNamePost = out
        displayNameTag = tag
        return out
    }

    /** 显示歌手名包含命中下标（升序） */
    private fun displayNameContainsHits(idx: Idx, q: String): IntArray {
        val out = ArrayList<Int>()
        for ((name, arr) in displayNamePostings(idx)) {
            if (!name.contains(q)) continue
            for (i in arr) out.add(i)
        }
        if (out.isEmpty()) return IntArray(0)
        out.sort()
        return out.toIntArray()
    }

    /** 关键词候选下标（歌名包含 ∪ 首拼包含；category 模式再 ∪ 歌手名包含） */
    private fun keywordCandidates(idx: Idx, q: String, matchSinger: Boolean): IntArray {
        val chars = charsOf(q)
        val tSup = smallest(idx.titlePost, chars)
        val pSup = smallest(idx.pyPost, chars)
        val cand = when {
            tSup == null && pSup == null -> IntArray(0)
            tSup == null -> pSup!!
            pSup == null -> tSup
            else -> union(tSup, pSup)
        }
        val candU = dedupeSorted(cand)
        val out = ArrayList<Int>(candU.size)
        for (i in candU) {
            if (idx.titles[i].contains(q, ignoreCase = true) || idx.pys[i].contains(q)) out.add(i)
        }
        if (!matchSinger) return out.toIntArray()
        val hit = displayNameContainsHits(idx, q)
        if (hit.isEmpty()) return out.toIntArray()
        return union(out.toIntArray(), hit)
    }

    /**
     * 歌手名候选下标：显示名包含关键字（对齐 Win 的 s.Singer LIKE 口径）。
     * 手机点歌「只搜歌手」走这条路径。
     */
    private fun singerNameCandidates(idx: Idx, q: String): IntArray {
        if (q.isEmpty()) return IntArray(0)
        val lower = q.lowercase()
        val out = ArrayList<Int>()
        for ((name, arr) in displayNamePostings(idx)) {
            if (!name.contains(lower)) continue
            for (i in arr) out.add(i)
        }
        if (out.isEmpty()) return IntArray(0)
        out.sort()
        return out.toIntArray()
    }

    /** 分类候选下标：分类值包含关键字 */
    private fun categoryCandidates(idx: Idx, cate: String): IntArray {
        val q = cate.trim().lowercase()
        if (q.isEmpty() || q == "全部") return IntArray(0)
        var out: IntArray? = null
        for ((k, arr) in idx.catePost) {
            if (!k.contains(q)) continue
            out = if (out == null) arr else union(out, arr)
        }
        return out ?: IntArray(0)
    }

    /** 歌手候选下标：singer_id 命中 ∪ 显示名命中（含槽位成员） */
    private fun singerCandidates(idx: Idx, singerId: Int, name: String): IntArray {
        val byId = if (singerId > 0) idx.bySingerId[singerId] ?: IntArray(0) else IntArray(0)
        val byName = if (name.isBlank()) IntArray(0)
        else idx.bySingerName[name.trim().lowercase()] ?: IntArray(0)
        return union(byId, byName)
    }

    /** 多维求交查询：返回命中下标（升序 = 点播热度序） */
    fun queryIds(idx: Idx, spec: QuerySpec): IntArray {
        val n = idx.n
        val kw = spec.keyword.trim()
        val q = kw.lowercase()
        val isCatMode = spec.searchMode.equals("category", ignoreCase = true)
        val lang = spec.language.trim()
        val cat = spec.category.trim()
        val sName = spec.singerName.trim()
        val catOn = cat.isNotEmpty() && cat != "全部"
        val langOn = lang.isNotEmpty() && lang != "全部"
        val singerOn = spec.singerId > 0 || sName.isNotEmpty()

        var acc: IntArray? = null
        if (q.isNotEmpty()) {
            acc = if (spec.searchMode.equals("singer", ignoreCase = true))
                singerNameCandidates(idx, q)
            else keywordCandidates(idx, q, isCatMode)
        }
        if (catOn) {
            val c = categoryCandidates(idx, cat)
            acc = if (acc == null) c else intersect(acc, c)
        }
        if (singerOn) {
            val s = singerCandidates(idx, spec.singerId, sName)
            acc = if (acc == null) s else intersect(acc, s)
        }

        val matched: IntArray
        if (acc == null) {
            val buf = IntArray(n)
            var w = 0
            for (i in 0 until n) {
                if (langOn && !langOk(lang, idx.langs[i])) continue
                if (spec.isNew && !idx.newFlags[i]) continue
                buf[w++] = i
            }
            matched = if (w == buf.size) buf else buf.copyOf(w)
        } else {
            val buf = IntArray(acc.size)
            var w = 0
            for (i in acc) {
                if (langOn && !langOk(lang, idx.langs[i])) continue
                if (spec.isNew && !idx.newFlags[i]) continue
                buf[w++] = i
            }
            matched = if (w == buf.size) buf else buf.copyOf(w)
        }

        // 新歌且无关键词 → 按 id 倒序
        if (spec.isNew && q.isEmpty()) {
            val order = IntArray(matched.size) { it }
            for (i in 1 until order.size) {
                val cur = order[i]
                var j = i - 1
                while (j >= 0 && idx.ids[matched[order[j]]] < idx.ids[matched[cur]]) {
                    order[j + 1] = order[j]
                    j--
                }
                order[j + 1] = cur
            }
            return IntArray(matched.size) { matched[order[it]] }
        }

        // 关键词为纯字母 → 精确 / 前缀 / 包含 三档分级
        if (q.isNotEmpty() && q.all { it in 'a'..'z' }) {
            val grade = ByteArray(matched.size)
            var n0 = 0; var n1 = 0
            for (p in matched.indices) {
                val i = matched[p]
                val t = idx.titles[i]; val py = idx.pys[i]
                val g = when {
                    py == q || t.equals(q, ignoreCase = true) -> 0
                    py.startsWith(q) || t.startsWith(q, ignoreCase = true) -> 1
                    else -> 2
                }
                grade[p] = g.toByte()
                if (g == 0) n0++ else if (g == 1) n1++
            }
            val out = IntArray(matched.size)
            var k0 = 0
            var k1 = n0
            var k2 = n0 + n1
            for (p in matched.indices) {
                when (grade[p].toInt()) {
                    0 -> out[k0++] = matched[p]
                    1 -> out[k1++] = matched[p]
                    else -> out[k2++] = matched[p]
                }
            }
            return out
        }
        return matched
    }

    /**
     * 搜索命中下标（不物化 Song 对象）：分页用——
     * 先拿全量命中下标，再按页切片物化，避免一次性构造大量 Song。
     */
    fun searchIds(idx: Idx, raw: String, lang: String, limit: Int): IntArray {
        val q = raw.lowercase()
        if (q.isEmpty()) {
            val out = ArrayList<Int>(minOf(limit, idx.n))
            for (i in 0 until minOf(limit, idx.n)) {
                if (langOk(lang, idx.langs[i])) out.add(i)
            }
            return out.toIntArray()
        }
        val tCand = smallest(idx.titlePost, charsOf(q))
        val pCand = smallest(idx.pyPost, charsOf(q))
        var cand: IntArray = when {
            tCand == null -> IntArray(0)
            pCand == null -> tCand
            else -> union(tCand, pCand)
        }
        cand = dedupeSorted(cand)
        if (cand.isEmpty()) return IntArray(0)

        val out = ArrayList<Int>(minOf(limit, idx.n))
        if (q.all { it in 'a'..'z' }) {
            val seen = HashSet<Int>()
            for (i in cand) {
                if (!langOk(lang, idx.langs[i])) continue
                val t = idx.titles[i]; val py = idx.pys[i]
                if (py == q || py.startsWith(q) || t.startsWith(q, ignoreCase = true)) {
                    out.add(i); seen.add(i)
                    if (out.size >= limit) return out.toIntArray()
                }
            }
            for (i in cand) {
                if (i in seen) continue
                if (!langOk(lang, idx.langs[i])) continue
                if (idx.pys[i].contains(q) || idx.titles[i].contains(q, ignoreCase = true)) {
                    out.add(i); if (out.size >= limit) break
                }
            }
            return out.toIntArray()
        }
        for (i in cand) {
            if (!langOk(lang, idx.langs[i])) continue
            if (idx.titles[i].contains(q, ignoreCase = true) || idx.pys[i].contains(q)) {
                out.add(i); if (out.size >= limit) break
            }
        }
        return out.toIntArray()
    }

    private const val TAG = "YcIndex"
}
