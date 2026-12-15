package com.local.ktv

internal class MissingSongAddress : java.io.IOException("歌源暂未返回下载地址，请稍后重试")

/** 已登录但地址为空时先同步队列，仍为空才恢复会话。其他异常直接返回调用方。 */
internal fun <T> resolveDownloadAddress(
    notifyOrder: () -> Unit,
    relogin: () -> Unit,
    request: () -> T,
): T {
    try {
        return request()
    } catch (_: MissingSongAddress) {
        notifyOrder()
    }
    try {
        return request()
    } catch (_: MissingSongAddress) {
        relogin()
        notifyOrder()
    }
    return request()
}

internal fun downloadOrders(queue: List<String>, active: List<String>, number: String): List<String> {
    val orders = queue.filter { it.matches(Regex("\\d{1,16}")) }.toMutableList()
    for (item in active + number) {
        if (item !in orders && item.matches(Regex("\\d{1,16}"))) orders.add(item)
    }
    return orders
}

/** Recovery is bounded per song and only applies to an explicitly expired media URL. */
internal class IgebaDownloadRecovery(
    private val notifyOrder: () -> Unit,
    private val refreshAddress: () -> Unit,
    private val relogin: () -> Unit,
) {
    private var attempts = 0
    fun recover(code: Int, detail: String): Boolean {
        if (code != 403 || !detail.contains("expired", ignoreCase = true) || attempts >= 3) return false
        attempts++
        if (attempts == 3) relogin()
        if (attempts == 1 || attempts == 3) notifyOrder()
        refreshAddress()
        return true
    }
}
