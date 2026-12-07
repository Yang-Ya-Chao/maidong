package com.local.ktv.player

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

/*
 * 麦动 KTV（https://gitee.com/yangyachao-X/maidong-ktv）衍生贡献
 * YC 曲库 / YC 在线解密播放模块 —— 由 by耗子 提供
 * 原作者：麦动开发者（抖音@杨家三郎）
 * 本衍生版本遵循仓库根目录《麦动 App 软件许可及非商用协议》。
 */

/**
 * YC 加密流式解密数据源（Media3 DataSource），本地文件与 HTTP 直链共用。
 *
 * 工作方式：ExoPlayer 顺序读、seek 时以新 position 重新 open，
 * 因此本类只需在每次 read 后对读到的数据按绝对位置做解密转换（[YcDecryptor.transformInPlace]）。
 *
 * 字节来源按 scheme 分流：
 *  - file://  -> RandomAccessFile（本地样本 / 已下载缓存）
 *  - http(s)  -> 内层 DefaultHttpDataSource（原生 302 跟随 + Range seek），
 *                返回的仍是对上层完全透明的解密后标准 MP4 字节流。
 *
 * moov 位置探测：按 MP4 顶层 box 链精确定位（只读少量字节），
 * 失败再回退到头/尾窗口扫描；结果按 URL 缓存，反复 open 零开销。
 */
@UnstableApi
class YcDataSource(
    /** 远程字节源工厂；为空时使用默认 DefaultHttpDataSource */
    private val remoteFactory: DataSource.Factory? = null,
) : BaseDataSource(true) {

    private var uri: Uri? = null
    private var raf: RandomAccessFile? = null
    private var remote: DataSource? = null
    private var absPos: Long = 0
    private var skipBlock: Long = -1
    private var remaining: Long = 0

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        closeStreams()
        uri = dataSpec.uri
        val scheme = dataSpec.uri.scheme?.lowercase()
        return if (scheme == "http" || scheme == "https") openRemote(dataSpec) else openLocal(dataSpec)
    }

    private fun openLocal(dataSpec: DataSpec): Long {
        val path = dataSpec.uri.path ?: throw IOException("YcDataSource 需要 file:// URI")
        val file = File(path)
        if (!file.isFile) throw IOException("文件不存在: $path")

        val raf = RandomAccessFile(file, "r")
        this.raf = raf
        skipBlock = YcDecryptor.getSkipBlock(file)
        raf.seek(dataSpec.position)
        absPos = dataSpec.position
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong())
            dataSpec.length else file.length() - dataSpec.position
        transferStarted(dataSpec)
        Log.i(TAG, "open(local) pos=${dataSpec.position} skip=$skipBlock fileLen=${file.length()}")
        return remaining
    }

    private fun openRemote(dataSpec: DataSpec): Long {
        val factory = remoteFactory ?: DefaultHttpDataSource.Factory()
        val ds = factory.createDataSource()
        remote = ds
        val avail = ds.open(dataSpec)
        absPos = dataSpec.position
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else avail
        skipBlock = remoteSkipBlock(dataSpec.uri.toString(), factory)
        transferStarted(dataSpec)
        Log.i(TAG, "open(remote) pos=${dataSpec.position} avail=$avail skip=$skipBlock")
        return remaining
    }

    @Throws(IOException::class)
    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val toRead = minOf(length.toLong(), remaining).toInt()
        val n = remote?.read(target, offset, toRead)
            ?: raf?.read(target, offset, toRead)
            ?: throw IOException("数据源已关闭")
        if (n <= 0) return C.RESULT_END_OF_INPUT
        YcDecryptor.transformInPlace(target, offset, n, absPos, skipBlock)
        absPos += n
        remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    /**
     * 透传内层 HTTP 响应头。MP4 解析器依赖 Content-Length / Content-Range 定位文件尾部，
     * 缺失时「moov at end」文件无法解析。
     */
    override fun getResponseHeaders(): Map<String, List<String>> =
        remote?.getResponseHeaders() ?: emptyMap()

    @Throws(IOException::class)
    override fun close() {
        uri = null
        closeStreams()
    }

    private fun closeStreams() {
        try {
            remote?.close()
        } finally {
            remote = null
        }
        try {
            raf?.close()
        } finally {
            raf = null
        }
    }
}

// ---------------------------------------------------------------------------
// 远程 moov 探测
// ---------------------------------------------------------------------------

/** 头部探测窗口：4MB，faststart（moov 在头）的文件在此范围内 */
private const val HEAD_WINDOW: Long = 4L * 1024 * 1024

/** 尾部探测窗口：8MB，moov-at-end 的文件其 moov 起点在此范围内 */
private const val TAIL_WINDOW: Long = 8L * 1024 * 1024

/** 顶层 box 链遍历上限，防止畸形文件导致死循环 */
private const val MAX_TOP_BOXES = 8

/** 远程探测结果缓存（url -> skipBlock），避免每次 seek 重新扫窗口 */
private val remoteSkipCache = ConcurrentHashMap<String, Long>()

private fun remoteSkipBlock(url: String, factory: DataSource.Factory): Long {
    remoteSkipCache[url]?.let { return it }
    val skip = try {
        probeRemote(url, factory)
    } catch (e: Exception) {
        Log.w(TAG, "远程 moov 探测失败，按「全部奇数块解密」处理: ${e.message}")
        return -1L
    }
    remoteSkipCache[url] = skip
    return skip
}

private fun probeRemote(url: String, factory: DataSource.Factory): Long {
    val uri = Uri.parse(url)
    val total = remoteLength(factory, uri)
    if (total <= 0L) {
        Log.w(TAG, "远程长度未知，跳过 moov 探测: $url")
        return -1L
    }

    // 首选：沿 MP4 顶层 box 链精确定位 moov（每次只读 8~16 字节）
    findMoovByBoxChain(factory, uri, total)?.let { return it }

    // 回退：头/尾窗口扫描
    val headLen = minOf(total, HEAD_WINDOW).toInt()
    httpRead(factory, uri, 0L, headLen)?.let { head ->
        YcDecryptor.scanMoovBuffer(head, 0L)?.let { return it }
    }
    val tailStart = maxOf(0L, total - TAIL_WINDOW)
    if (tailStart > 0L) {
        httpRead(factory, uri, tailStart, (total - tailStart).toInt())?.let { tail ->
            YcDecryptor.scanMoovBuffer(tail, tailStart)?.let { return it }
        }
    }

    Log.w(TAG, "远程 moov 未命中（总长 $total），按「全部奇数块解密」处理: $url")
    return -1L
}

/**
 * 沿 MP4 顶层 box 链定位 moov。
 *
 * ftyp 之后通常是 mdat，其 size 字段给出 moov（moov-at-end）的精确起点；
 * faststart 布局则 moov 直接跟在 ftyp 之后。两种布局都能用极少的请求定位。
 *
 * 返回 null 表示无法确定（调用方回退到窗口扫描）。
 */
private fun findMoovByBoxChain(factory: DataSource.Factory, uri: Uri, total: Long): Long? {
    var offset = 0L
    repeat(MAX_TOP_BOXES) {
        val header = httpRead(factory, uri, offset, 8) ?: return null
        if (header.size < 8) return null
        val size32 = readInt32BE(header, 0)
        val type = header.copyOfRange(4, 8)
        if (type.contentEquals(YcDecryptor.PLAIN_MOOV)) {
            // 明文 moov：其所在块整体未加密，解密时需跳过
            return (offset + 4) / YcDecryptor.CRYPT_SIZE
        }
        if (type.contentEquals(YcDecryptor.ENCRYPTED_MOOV)) {
            // 加密形态 moov：所有奇数块都要解密
            return -1L
        }

        var boxSize = size32.toLong()
        var headerSize = 8L
        if (size32 == 1) {
            // 64 位扩展长度
            val ext = httpRead(factory, uri, offset + 8, 8) ?: return null
            if (ext.size < 8) return null
            boxSize = readInt64BE(ext, 0)
            headerSize = 16L
        } else if (size32 == 0) {
            // 延伸到文件末尾，其后不可能再有 moov
            return null
        }
        if (boxSize < headerSize) return null
        val next = offset + boxSize
        if (next <= offset || next > total) return null
        offset = next
    }
    return null
}

/** 取远程文件总长度（只读响应头，不读正文） */
private fun remoteLength(factory: DataSource.Factory, uri: Uri): Long {
    // Range: bytes=0-0 —— 服务端返回 Content-Range: bytes 0-0/TOTAL
    val ds = factory.createDataSource()
    try {
        ds.open(DataSpec.Builder().setUri(uri).setPosition(0L).setLength(1L).build())
        val headers = ds.getResponseHeaders()
        headers["Content-Range"]?.lastOrNull()?.substringAfterLast('/')?.trim()?.toLongOrNull()
            ?.takeIf { it > 0 }?.let { return it }
        headers["Content-Length"]?.firstOrNull()?.trim()?.toLongOrNull()
            ?.takeIf { it > 0 }?.let { return it }
        return -1L
    } catch (e: Exception) {
        Log.w(TAG, "取远程文件长度失败: ${e.message}")
        return -1L
    } finally {
        runCatching { ds.close() }
    }
}

/** 单次 HTTP Range 读；读空返回 null。 */
private fun httpRead(factory: DataSource.Factory, uri: Uri, pos: Long, len: Int): ByteArray? {
    val ds = factory.createDataSource()
    try {
        val spec = DataSpec.Builder().setUri(uri).setPosition(pos).setLength(len.toLong()).build()
        val avail = ds.open(spec)
        if (avail == 0L) return null
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = ds.read(buf, off, len - off)
            if (n == C.RESULT_END_OF_INPUT) break
            off += n
        }
        return when {
            off == 0 -> null
            off == len -> buf
            else -> buf.copyOf(off)
        }
    } finally {
        runCatching { ds.close() }
    }
}

private fun readInt32BE(buf: ByteArray, off: Int): Int =
    ((buf[off].toInt() and 0xFF) shl 24) or
            ((buf[off + 1].toInt() and 0xFF) shl 16) or
            ((buf[off + 2].toInt() and 0xFF) shl 8) or
            (buf[off + 3].toInt() and 0xFF)

private fun readInt64BE(buf: ByteArray, off: Int): Long {
    var value = 0L
    for (i in 0 until 8) value = (value shl 8) or (buf[off + i].toLong() and 0xFF)
    return value
}

private const val TAG = "YcDS"
