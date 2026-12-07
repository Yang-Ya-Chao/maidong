package com.local.ktv.player

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

/*
 * 麦动 KTV（https://gitee.com/yangyachao-X/maidong-ktv）衍生贡献
 * YC 曲库 / YC 在线解密播放模块 —— 由 by耗子 提供
 * 原作者：麦动开发者（抖音@杨家三郎）
 * 本衍生版本遵循仓库根目录《麦动 App 软件许可及非商用协议》。
 */

/**
 * YC 加密视频解密器。
 *
 * 加密规则：奇数块（块1,3,5,...）每个字节 +8；块0 与偶数块不加密。
 * 解密规则：对加密块每个字节 -8（自逆运算，低 8 位等价）。
 * moov 保护：moov atom 所在块若为明文形态，则该块整体未被加密（跳过）；
 *           若探测到的是加密形态 moov，则所有奇数块都必须解密。
 * 解密上限：PLAYER_LIMIT（约 48.5MB）之后的文件内容为明文，不处理。
 *
 * 算法是纯位置映射（无密钥、无跨块状态），因此天然支持流式解密与 seek：
 * 对任意一段 [absPos, absPos+n) 的数据按其绝对位置逐字节转换即可，
 * 这是 [transformInPlace] 提供的能力，供播放器 DataSource 使用。
 */
object YcDecryptor {

    /** 加密块大小：800 KB */
    const val CRYPT_SIZE: Long = 819200L

    /** 解密上限：约 48.5MB，之后的文件内容为明文 */
    const val PLAYER_LIMIT: Long = 50790400L

    /** moov 探测分块大小：1 MB */
    const val PROBE_CHUNK = 1 shl 20

    /** 分块探测时向前回读的重叠字节，避免 4CC 落在块边界被漏掉 */
    const val PROBE_OVERLAP = 16

    /** 明文 moov 的 4CC */
    val PLAIN_MOOV = "moov".toByteArray(Charsets.US_ASCII)

    /** 加密形态 moov 的 4CC（每字节 +8） */
    val ENCRYPTED_MOOV = ByteArray(4) { (PLAIN_MOOV[it].toInt() + 8).toByte() }

    // moov 探测结果缓存（探测需全文件扫描一次，缓存后 DataSource 反复 open 无开销）
    private val skipBlockCache = ConcurrentHashMap<String, Long>()

    /** 判断绝对位置是否落在奇数加密块 */
    fun isOddBlock(position: Long): Boolean {
        val blockIndex = position / CRYPT_SIZE
        return blockIndex > 0 && blockIndex % 2 == 1L
    }

    /**
     * 返回该文件的 skipBlock（moov 所在明文块索引）；
     * -1 表示无跳过块（未找到明文 moov，或 moov 为加密形态需解密）。
     * 结果按「绝对路径 + 文件长度」缓存。
     */
    fun getSkipBlock(file: File): Long {
        val key = "${file.absolutePath}:${file.length()}"
        skipBlockCache[key]?.let { return it }
        val skip = probeMoovBlock(file)
        skipBlockCache[key] = skip
        return skip
    }

    /**
     * 随机区间读取器：本地文件与 HTTP Range 各自实现，让 moov 探测与字节来源解耦。
     * 返回 null 表示已到输入末尾（或该区间不可读）。
     */
    fun interface RangeReader {
        /** 读取 [pos, pos+len) 至多 len 字节 */
        fun read(pos: Long, len: Int): ByteArray?
    }

    /**
     * 在区间 [start, end) 内分块扫描 moov 4CC（明文 "moov" 或加密形态，即每字节 +8）。
     *
     * 返回值：
     *  - null      未命中 moov
     *  - -1L       命中「加密形态 moov」→ 所有奇数块都要解密
     *  - >= 0      命中「明文 moov」→ 其所在块整体未加密，解密时需跳过该块
     *
     * 偶数块本来就不加密，跳过与否无影响，故命中明文 moov 时直接返回所在块。
     */
    fun probeMoov(reader: RangeReader, start: Long, end: Long): Long? {
        val plain = PLAIN_MOOV
        val encrypted = ENCRYPTED_MOOV
        var pos = start
        while (pos < end) {
            val want = minOf(PROBE_CHUNK.toLong(), end - pos).toInt()
            // 向前回读少量重叠字节，避免 4CC 落在分块边界被漏掉
            val from = maxOf(start, pos - PROBE_OVERLAP)
            val buf = reader.read(from, (pos + want - from).toInt()) ?: break
            val n = buf.size
            if (n < 4) break
            var idx = 0
            while (idx <= n - 4) {
                val isPlain = matchesAt(buf, idx, n, plain)
                if (isPlain || matchesAt(buf, idx, n, encrypted)) {
                    // 前 4 字节为 atom size（大端）；idx < 4 时无完整 size 可验证，跳过
                    if (idx >= 4) {
                        val size = readInt32BE(buf, idx - 4)
                        if (size >= 8 && size < 100_000_000L) {
                            return if (isPlain) (from + idx) / CRYPT_SIZE else -1L
                        }
                    }
                }
                idx++
            }
            pos += want
        }
        return null
    }

    /**
     * 在已加载的缓冲区里扫描 moov 4CC（明文 "moov" 或加密形态，即每字节 +8），
     * 命中后验证前 4 字节 atom size 合理性（8 <= size < 100MB）。
     *
     * 返回值与 [probeMoov] 一致：null = 未命中；-1L = 加密形态 moov；>= 0 = 明文 moov 所在块。
     */
    fun scanMoovBuffer(buf: ByteArray, basePos: Long): Long? {
        val n = buf.size
        if (n < 4) return null
        val plain = PLAIN_MOOV
        val encrypted = ENCRYPTED_MOOV
        var idx = 0
        while (idx <= n - 4) {
            val isPlain = matchesAt(buf, idx, n, plain)
            if (isPlain || matchesAt(buf, idx, n, encrypted)) {
                // 前 4 字节为 atom size（大端）；idx < 4 时无完整 size 可验证，跳过
                if (idx >= 4) {
                    val size = readInt32BE(buf, idx - 4)
                    if (size >= 8 && size < 100_000_000L) {
                        return if (isPlain) (basePos + idx) / CRYPT_SIZE else -1L
                    }
                }
            }
            idx++
        }
        return null
    }

    /** 本地文件：全文件扫描 moov */
    private fun probeMoovBlock(file: File): Long {
        val fileLength = file.length()
        if (fileLength < 8) return -1L
        RandomAccessFile(file, "r").use { raf ->
            val reader = RangeReader { pos, len ->
                raf.seek(pos)
                val buf = ByteArray(len)
                val got = raf.read(buf)
                when {
                    got <= 0 -> null
                    got == len -> buf
                    else -> buf.copyOf(got)
                }
            }
            return probeMoov(reader, 0L, fileLength) ?: -1L
        }
    }

    private fun matchesAt(buf: ByteArray, idx: Int, limit: Int, pattern: ByteArray): Boolean {
        for (k in pattern.indices) {
            if (idx + k >= limit || buf[idx + k] != pattern[k]) return false
        }
        return true
    }

    private fun readInt32BE(buf: ByteArray, off: Int): Long =
        ((buf[off].toLong() and 0xFF) shl 24) or
            ((buf[off + 1].toLong() and 0xFF) shl 16) or
            ((buf[off + 2].toLong() and 0xFF) shl 8) or
            (buf[off + 3].toLong() and 0xFF)

    /**
     * 就地解密 buffer[offset, offset+length) —— 对应文件绝对位置 absPos 起的数据。
     *
     * 按块边界分段，每段判断：
     * needDecrypt = absPos < PLAYER_LIMIT && 奇数块 && 块 != skipBlock
     * 命中则整段字节 -8。
     *
     * 这是流式播放的核心操作：Player DataSource 读取任意一段数据后调用即可，
     * seek 时由上层重新 open 到新位置，本方法基于绝对位置正确处理任意分段。
     */
    fun transformInPlace(buffer: ByteArray, offset: Int, length: Int, absPos: Long, skipBlock: Long) {
        var segStart = offset
        val end = offset + length
        while (segStart < end) {
            val segStartAbs = absPos + (segStart - offset)
            val blockIndex = segStartAbs / CRYPT_SIZE
            val blockEndAbs = (blockIndex + 1) * CRYPT_SIZE
            val segEnd = if (blockEndAbs - segStartAbs >= end - segStart) end
            else (offset + (blockEndAbs - absPos)).toInt()

            val needDecrypt = segStartAbs < PLAYER_LIMIT &&
                    blockIndex > 0 && blockIndex % 2 == 1L && blockIndex != skipBlock

            if (needDecrypt) {
                // 解密区在 PLAYER_LIMIT 处截断（PLAYER_LIMIT 本身块对齐，此为防御性边界）
                val decEnd = if (PLAYER_LIMIT - segStartAbs >= segEnd - segStart) segEnd
                else (offset + (PLAYER_LIMIT - absPos)).toInt()
                var j = segStart
                while (j < decEnd) {
                    buffer[j] = (buffer[j] - 8).toByte()
                    j++
                }
            }
            segStart = segEnd
        }
    }

    /**
     * 完整解密文件到输出路径（测试与降级用途）。
     * 与 PC 端 DecryptFile 逐字节等价，返回实际被解密（修改）的字节数。
     */
    fun decryptFile(input: File, output: File): Long {
        val fileLength = input.length()
        val decryptLimit = minOf(PLAYER_LIMIT, fileLength)
        val skipBlock = getSkipBlock(input)

        FileInputStream(input).use { ins ->
            FileOutputStream(output).use { outs ->
                val buf = ByteArray(1 shl 20)
                var filePos = 0L
                var decrypted = 0L
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    if (filePos < decryptLimit) {
                        var segStart = 0
                        while (segStart < n) {
                            val segStartAbs = filePos + segStart
                            val blockIndex = segStartAbs / CRYPT_SIZE
                            val blockEndAbs = (blockIndex + 1) * CRYPT_SIZE
                            val segEnd = if (blockEndAbs - segStartAbs >= n - segStart) n
                            else (blockEndAbs - filePos).toInt()

                            val needDecrypt = segStartAbs < PLAYER_LIMIT &&
                                    blockIndex > 0 && blockIndex % 2 == 1L && blockIndex != skipBlock
                            if (needDecrypt) {
                                val decEnd = if (PLAYER_LIMIT - segStartAbs >= segEnd - segStart) segEnd
                                else (PLAYER_LIMIT - filePos).toInt()
                                var j = segStart
                                while (j < decEnd) {
                                    buf[j] = (buf[j] - 8).toByte()
                                    j++
                                }
                                decrypted += decEnd - segStart
                            }
                            segStart = segEnd
                        }
                    }
                    outs.write(buf, 0, n)
                    filePos += n
                }
                return decrypted
            }
        }
    }
}
