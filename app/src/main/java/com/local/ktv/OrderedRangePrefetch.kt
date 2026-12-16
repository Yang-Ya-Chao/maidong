package com.local.ktv

import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

/** 仅统计最近三秒的实际读取量，合并相邻读取以限制采样开销。由任务锁保护。 */
internal class TransferRate {
    private class Sample(val time: Long, var bytes: Long)
    private val samples = ArrayDeque<Sample>()
    private var first: Long? = null
    private val window = 3_000_000_000L

    private fun expire(now: Long) {
        while (samples.isNotEmpty() && now - samples.first.time >= window) samples.removeFirst()
    }

    fun record(bytes: Int, now: Long = System.nanoTime()) {
        if (bytes <= 0) return
        if (first == null) first = now
        expire(now)
        val last = samples.peekLast()
        if (last != null && now - last.time < 50_000_000L) last.bytes += bytes.toLong()
        else samples.addLast(Sample(now, bytes.toLong()))
    }

    fun bytesPerSecond(now: Long = System.nanoTime()): Long {
        val start = first ?: return 0L
        expire(now)
        val elapsed = (now - start).coerceIn(250_000_000L, window)
        return (samples.sumOf { it.bytes } * 1_000_000_000.0 / elapsed).toLong()
    }
}

/** 活跃列表只包含正在分片传输的任务，按创建顺序分配余量。 */
internal object RangeBudget {
    const val TOTAL = 16
    const val PER_SONG = 8

    fun limit(id: String, active: List<String>, playing: String?): Int {
        if (active.size <= TOTAL / PER_SONG || id == playing) return PER_SONG
        val priority = playing != null && playing in active
        val others = if (priority) active.filterNot { it == playing } else active
        val available = if (priority) TOTAL - PER_SONG else TOTAL
        val extra = if (others.indexOf(id) in 0 until (available % others.size)) 1 else 0
        return (available / others.size + extra).coerceIn(1, PER_SONG)
    }
}

/** 并发预取，按偏移顺序提交已校验的分片。 */
internal object OrderedRangePrefetch {
    fun <T> transfer(start: Long, total: Long, chunk: Int, executor: ExecutorService,
                     cancelled: () -> Boolean, fetch: (Long, Long) -> T,
                     commit: (Long, Long, T) -> Unit, limit: () -> Int = { RangeBudget.PER_SONG }) {
        require(start in 0..total && chunk > 0)
        data class Pending<T>(val start: Long, val stop: Long, val future: Future<T>)
        val pending = ArrayDeque<Pending<T>>()
        var scheduled = start
        fun fill() {
            val capacity = limit().coerceIn(1, RangeBudget.PER_SONG)
            while (pending.size < capacity && scheduled < total) {
                if (cancelled()) throw IOException("下载已暂停")
                val from = scheduled
                val until = minOf(total, from + chunk)
                pending.addLast(Pending(from, until, executor.submit<T> { fetch(from, until) }))
                scheduled = until
            }
        }
        try {
            fill()
            while (pending.isNotEmpty()) {
                if (cancelled()) throw IOException("下载已暂停")
                val next = pending.first
                val data = try { next.future.get() }
                catch (error: ExecutionException) {
                    throw (error.cause as? Exception ?: IOException("分段下载失败", error.cause))
                }
                if (cancelled()) throw IOException("下载已暂停")
                commit(next.start, next.stop, data)
                pending.removeFirst()
                fill()
            }
        } finally {
            pending.forEach { it.future.cancel(true) }
        }
    }
}
